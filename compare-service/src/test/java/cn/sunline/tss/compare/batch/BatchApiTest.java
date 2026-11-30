package cn.sunline.tss.compare.batch;

import cn.sunline.tss.compare.api.ApiExceptionHandler;
import cn.sunline.tss.compare.configuration.CacheReloader;
import cn.sunline.tss.compare.configuration.ConfigurationController;
import cn.sunline.tss.compare.configuration.ConfigurationRepository;
import cn.sunline.tss.compare.configuration.ConfigurationService;
import cn.sunline.tss.compare.database.PasswordEncryption;
import cn.sunline.tss.compare.metadata.MetadataDbType;
import cn.sunline.tss.compare.metadata.MetadataSqlDialect;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.UUID;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class BatchApiTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final AtomicBoolean cacheFails = new AtomicBoolean();
    private final AtomicReference<String> cancelledBatch = new AtomicReference<>();
    private JdbcTemplate jdbc;
    private MockMvc mvc;

    @BeforeEach
    void setup() {
        setup(false);
    }

    private void setup(boolean fieldMatchByName) {
        setup(fieldMatchByName, MetadataDbType.GAUSSDB);
    }

    private void setup(boolean fieldMatchByName, MetadataDbType metadataType) {
        boolean gdb = metadataType == MetadataDbType.GDB;
        String mode = gdb ? "MySQL" : "PostgreSQL";
        var source = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=" + mode + ";DB_CLOSE_DELAY=-1", "sa", "");
        var schema = new FileSystemResource(gdb ? "../sql/create_bcomp_gdb.sql" : "../sql/create_bcomp_new.sql");
        try {
            String ddl = schema.getContentAsString(StandardCharsets.UTF_8).replace("START TRANSACTION;", "BEGIN;");
            new ResourceDatabasePopulator(new ByteArrayResource(ddl.getBytes(StandardCharsets.UTF_8))).execute(source);
        } catch (java.io.IOException exception) {
            throw new java.io.UncheckedIOException(exception);
        }
        jdbc = new JdbcTemplate(source);
        CacheReloader cache = () -> { if (cacheFails.get()) throw new IllegalStateException("secret-jdbc-message"); };
        cn.sunline.tss.compare.JobLauncher launcher = new cn.sunline.tss.compare.JobLauncher() {
            @Override public void submit(String[] args) { }
            @Override public void cancelBatch(String batchId) { cancelledBatch.set(batchId); }
        };
        var service = new BatchService(new BatchRepository(source, 30, MetadataSqlDialect.forType(metadataType)),
            cache, new MockEnvironment(), launcher, fieldMatchByName);
        var configurationService = new ConfigurationService(new ConfigurationRepository(source, 30), cache);
        mvc = MockMvcBuilders.standaloneSetup(new BatchController(service), new ConfigurationController(configurationService))
            .setControllerAdvice(new ApiExceptionHandler()).build();
        jdbc.update("INSERT INTO TSS_BCOMP_DATABASE_CONFIG_NEW(DATABASE_ID,DATABASE_NAME,DATABASE_URL,DATABASE_USER,DATABASE_PASSWORD,DATABASE_DRIVER,DATABASE_ENCRYPTION) VALUES(1,'源库','jdbc:opengauss://source/db?currentSchema=business','u','secret','org.opengauss.Driver','0'),(2,'目标库','jdbc:opengauss://dest/db?currentSchema=business','u','secret','org.opengauss.Driver','0')");
        jdbc.update("""
            INSERT INTO TSS_BCOMP_DATABASE_CONFIG_NEW VALUES
              (3,'SIT','jdbc:postgresql://sit/db?currentSchema=business','u','sit-secret','org.postgresql.Driver','0',NULL),
              (4,'UAT','jdbc:postgresql://uat/db?currentSchema=business','u','uat-secret','org.postgresql.Driver','0',NULL)
            """);
    }

    @Test
    void everyScopeRequiresBothConnections() throws Exception {
        configurations(1);
        var original = request("ALL");
        String source = create(submission(original, preview(original))).path("batchId").asText();
        jdbc.update("UPDATE TSS_BCOMP_TASK_NEW SET TASK_STATE='4'");
        var selected = request("SELECTED");
        selected.putArray("configurationIds").add(1);
        for (ObjectNode full : new ObjectNode[]{original, selected, retry(source)}) {
            for (String side : new String[]{"originDatabaseId", "destinationDatabaseId"}) {
                var incomplete = full.deepCopy();
                incomplete.remove(side);
                previewError(incomplete, 400, "BATCH_CONNECTIONS_REQUIRED");
            }
            var missing = full.deepCopy();
            missing.remove(List.of("originDatabaseId", "destinationDatabaseId"));
            previewError(missing, 400, "BATCH_CONNECTIONS_REQUIRED");
            var submit = submission(full, preview(full));
            submit.putNull("destinationDatabaseId");
            mvc.perform(post("/api/batches").contentType(APPLICATION_JSON).content(submit.toString()))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("BATCH_CONNECTIONS_REQUIRED"));
        }
        assertThat(count("TSS_BCOMP_BATCH_NEW")).isEqualTo(1);
    }

    @ParameterizedTest
    @CsvSource({"ALL,GAUSSDB", "SELECTED,GDB"})
    void automaticBatchUsesEachConfigurationDirectionAndReplaysWithoutDuplicates(String scope, MetadataDbType metadataType) throws Exception {
        if (metadataType != MetadataDbType.GAUSSDB) setup(false, metadataType);
        keepTwoConnections();
        configurations(3);
        jdbc.update("UPDATE TSS_BCOMP_TABLE_SQL_NEW SET ORIG_DATABASE_ID=2,DEST_DATABASE_ID=1 WHERE BCOMP_INDEX=2");
        jdbc.update("UPDATE TSS_BCOMP_TABLE_SQL_NEW SET DEST_DATABASE_ID=1 WHERE BCOMP_INDEX=3");
        var request = automatic(request(scope));
        if (scope.equals("SELECTED")) request.putArray("configurationIds").add(3).add(1).add(2);
        var preview = preview(request);
        assertThat(preview.path("readyCount").asInt()).isEqualTo(3);
        assertThat(preview.path("databaseContext").isNull()).isTrue();
        assertDatabaseContext(preview.path("items").get(0), 1, "源库", 2, "目标库");
        assertDatabaseContext(preview.path("items").get(1), 2, "目标库", 1, "源库");
        assertDatabaseContext(preview.path("items").get(2), 1, "源库", 1, "源库");

        var submission = submission(request, preview);
        var batch = create(submission);
        assertThat(batch.path("databaseContext").isNull()).isTrue();
        assertThat(create(submission).path("batchId").asText()).isEqualTo(batch.path("batchId").asText());
        assertThat(count("TSS_BCOMP_BATCH_NEW")).isEqualTo(1);
        assertThat(jdbc.query("""
            SELECT ORIGIN_DATABASE_ID,ORIGIN_DATABASE_NAME,DESTINATION_DATABASE_ID,DESTINATION_DATABASE_NAME
            FROM TSS_BCOMP_TASK_NEW ORDER BY BCOMP_INDEX
            """, (row, i) -> List.of(row.getLong(1), row.getString(2), row.getLong(3), row.getString(4))))
            .containsExactly(List.of(1L, "源库", 2L, "目标库"), List.of(2L, "目标库", 1L, "源库"),
                List.of(1L, "源库", 1L, "源库"));
        var explicit = submission.deepCopy().put("useConfigurationDatabases", false)
            .put("originDatabaseId", 1).put("destinationDatabaseId", 2);
        mvc.perform(post("/api/batches").contentType(APPLICATION_JSON).content(explicit.toString()))
            .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("BATCH_REQUEST_CONFLICT"));
    }

    @Test
    void automaticFailedRetryUsesCurrentDefaultsAndPreservesSourceDatesAndTime() throws Exception {
        keepTwoConnections();
        configurations(2);
        var sourceRequest = request("ALL").put("verifyBusinessDate", "20260921").put("timeNode", "AM");
        var source = create(submission(sourceRequest, preview(sourceRequest))).path("batchId").asText();
        jdbc.update("""
            UPDATE TSS_BCOMP_TASK_NEW SET TASK_STATE='4',ORIGIN_DATABASE_ID=NULL,ORIGIN_DATABASE_NAME=NULL,
              DESTINATION_DATABASE_ID=NULL,DESTINATION_DATABASE_NAME=NULL WHERE BCOMP_INDEX=1
            """);
        jdbc.update("UPDATE TSS_BCOMP_TASK_NEW SET TASK_STATE='4' WHERE BCOMP_INDEX=2");
        jdbc.update("UPDATE TSS_BCOMP_TABLE_SQL_NEW SET ORIG_DATABASE_ID=2,DEST_DATABASE_ID=1 WHERE BCOMP_INDEX=1");
        jdbc.update("DELETE FROM TSS_BCOMP_CONF_NEW WHERE BCOMP_INDEX=2");
        var request = automatic(retry(source));
        var preview = preview(request);
        assertThat(preview.path("databaseContext").isNull()).isTrue();
        assertThat(preview.path("items").get(0).path("configurationChangeUnknown").asBoolean()).isTrue();
        assertDatabaseContext(preview.path("items").get(0), 2, "目标库", 1, "源库");
        assertThat(preview.path("items").get(1).path("issueCode").asText()).isEqualTo("CONFIGURATION_NOT_FOUND");
        assertThat(preview.path("items").get(1).has("databaseContext")).isFalse();

        request.putArray("excludedIds").add(2);
        var batch = create(submission(request, preview(request)));
        assertDatabaseContext(batch, 2, "目标库", 1, "源库");
        assertThat(jdbc.queryForMap("SELECT * FROM TSS_BCOMP_TASK_NEW WHERE TASK_BATCH=?", batch.path("batchId").asText()))
            .containsEntry("BCOMP_INDEX", 1L).containsEntry("TASK_BUSI_DATE", "20260922")
            .containsEntry("VERIFY_BUSINESS_DATE", "20260921").containsEntry("BCOMP_TIME_NODE", "AM");
    }

    @Test
    void automaticBatchAllowsOneConnectionForBothSidesButRejectsNoConnections() throws Exception {
        configurations(1);
        jdbc.update("DELETE FROM TSS_BCOMP_DATABASE_CONFIG_NEW WHERE DATABASE_ID<>1");
        jdbc.update("UPDATE TSS_BCOMP_TABLE_SQL_NEW SET DEST_DATABASE_ID=1");
        var request = automatic(request("ALL"));
        var preview = preview(request);
        assertDatabaseContext(preview, 1, "源库", 1, "源库");
        assertDatabaseContext(preview.path("items").get(0), 1, "源库", 1, "源库");
        assertDatabaseContext(create(submission(request, preview)), 1, "源库", 1, "源库");

        jdbc.update("DELETE FROM TSS_BCOMP_DATABASE_CONFIG_NEW");
        previewError(request, 400, "BATCH_CONNECTIONS_REQUIRED");
        assertThat(count("TSS_BCOMP_TASK_NEW")).isEqualTo(1);
    }

    @Test
    void automaticModeRequiresAnExplicitFlagWithoutEitherConnectionId() throws Exception {
        configurations(1);
        jdbc.update("DELETE FROM TSS_BCOMP_DATABASE_CONFIG_NEW WHERE DATABASE_ID=4");
        var automatic = automatic(request("ALL"));
        previewError(automatic, 400, "BATCH_CONNECTIONS_REQUIRED");
        keepTwoConnections();
        for (String side : List.of("originDatabaseId", "destinationDatabaseId")) {
            previewError(automatic.deepCopy().put(side, 1), 400, "INVALID_BATCH_REQUEST");
        }
        var explicit = automatic.deepCopy();
        explicit.remove("useConfigurationDatabases");
        previewError(explicit, 400, "BATCH_CONNECTIONS_REQUIRED");
        previewError(explicit.put("useConfigurationDatabases", false), 400, "BATCH_CONNECTIONS_REQUIRED");
        previewError(explicit.putNull("useConfigurationDatabases"), 400, "BATCH_CONNECTIONS_REQUIRED");
        assertDatabaseContext(preview(automatic.deepCopy().putNull("originDatabaseId").putNull("destinationDatabaseId")),
            1, "源库", 2, "目标库");
    }

    @ParameterizedTest
    @MethodSource("invalidAutomaticConnectionFlags")
    void automaticConnectionFlagRejectsNonBooleanJson(String endpoint, String invalidValue) throws Exception {
        keepTwoConnections();
        configurations(1);
        var request = automatic(request("ALL"));
        if (endpoint.equals("/api/batches")) request = submission(request, preview(request));
        request.set("useConfigurationDatabases", mapper.readTree(invalidValue));

        mvc.perform(post(endpoint).contentType(APPLICATION_JSON).content(request.toString()))
            .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_BATCH_REQUEST"));
        assertThat(count("TSS_BCOMP_BATCH_NEW")).isZero();
        assertThat(count("TSS_BCOMP_TASK_NEW")).isZero();
    }

    private static Stream<Arguments> invalidAutomaticConnectionFlags() {
        return Stream.of("0", "1", "2", "-1", "1.0", "\"true\"", "\"false\"", "\"1\"", "\"\"", "[]", "[true]", "{}")
            .flatMap(value -> Stream.of("/api/batches/preview", "/api/batches").map(endpoint -> Arguments.of(endpoint, value)));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"-1", "1.5", "bad-id", "99"})
    void automaticBatchCanExcludeAnInvalidDefaultReference(String invalidId) throws Exception {
        keepTwoConnections();
        configurations(2);
        jdbc.execute("ALTER TABLE TSS_BCOMP_TABLE_SQL_NEW ALTER COLUMN DEST_DATABASE_ID VARCHAR(30)");
        jdbc.update("UPDATE TSS_BCOMP_TABLE_SQL_NEW SET DEST_DATABASE_ID=? WHERE BCOMP_INDEX=2", invalidId);
        var request = automatic(request("ALL"));
        var preview = preview(request);
        assertThat(preview.path("databaseContext").isNull()).isTrue();
        assertThat(preview.path("readyCount").asInt()).isEqualTo(1);
        assertThat(preview.path("blockedCount").asInt()).isEqualTo(1);
        assertThat(preview.path("items").get(1).path("issueCode").asText())
            .isEqualTo("99".equals(invalidId) ? "BATCH_DATABASE_NOT_FOUND" : "CONFIGURATION_INCOMPLETE");
        assertThat(preview.path("items").get(1).has("databaseContext")).isFalse();
        mvc.perform(post("/api/batches").contentType(APPLICATION_JSON).content(submission(request, preview).toString()))
            .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("BATCH_NOT_READY"));
        assertThat(count("TSS_BCOMP_TASK_NEW")).isZero();

        request.putArray("excludedIds").add(2);
        assertDatabaseContext(create(submission(request, preview(request))), 1, "源库", 2, "目标库");
        assertThat(jdbc.queryForList("SELECT BCOMP_INDEX FROM TSS_BCOMP_TASK_NEW", Long.class)).containsExactly(1L);
    }

    @Test
    void automaticBatchCanExcludeAnEndpointWithUnavailableCredentials() throws Exception {
        keepTwoConnections();
        configurations(2);
        jdbc.update("UPDATE TSS_BCOMP_TABLE_SQL_NEW SET DEST_DATABASE_ID=1 WHERE BCOMP_INDEX=1");
        jdbc.update("""
            UPDATE TSS_BCOMP_DATABASE_CONFIG_NEW SET DATABASE_ENCRYPTION='1',DATABASE_PASSWORD='private-ciphertext',
              DATABASE_GENERATERKEY='private-key' WHERE DATABASE_ID=2
            """);
        var request = automatic(request("ALL"));
        var preview = preview(request);
        assertThat(preview.path("readyCount").asInt()).isEqualTo(1);
        assertThat(preview.path("items").get(1).path("issueCode").asText()).isEqualTo("CONFIGURATION_INCOMPLETE");
        assertThat(preview.toString()).doesNotContain("private-ciphertext", "private-key", "jdbc:");
        request.putArray("excludedIds").add(2);
        assertDatabaseContext(create(submission(request, preview(request))), 1, "源库", 1, "源库");
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "INSERT INTO TSS_BCOMP_DATABASE_CONFIG_NEW(DATABASE_ID,DATABASE_NAME) VALUES(3,'新增连接')",
        "DELETE FROM TSS_BCOMP_DATABASE_CONFIG_NEW WHERE DATABASE_ID=2",
        "DELETE FROM TSS_BCOMP_DATABASE_CONFIG_NEW",
        "UPDATE TSS_BCOMP_TABLE_SQL_NEW SET DEST_DATABASE_ID=2",
        "UPDATE TSS_BCOMP_DATABASE_CONFIG_NEW SET DATABASE_PASSWORD='changed-secret' WHERE DATABASE_ID=1"
    })
    void automaticCreationRequiresFreshPreviewAfterInventoryDefaultOrEndpointChanges(String change) throws Exception {
        keepTwoConnections();
        configurations(1);
        jdbc.update("UPDATE TSS_BCOMP_TABLE_SQL_NEW SET DEST_DATABASE_ID=1");
        var request = automatic(request("ALL"));
        var submission = submission(request, preview(request));
        jdbc.update(change);
        stale(submission);
        assertThat(count("TSS_BCOMP_TASK_NEW")).isZero();
        assertThat(count("TSS_BCOMP_BATCH_NEW")).isZero();
    }

    @Test
    void explicitRetryIgnoresUnselectedConfigurationDefaults() throws Exception {
        keepTwoConnections();
        configurations(1);
        var request = request("ALL");
        var originalPreview = preview(request);
        assertDatabaseContext(originalPreview.path("items").get(0), 1, "源库", 2, "目标库");
        var submission = submission(request, originalPreview);
        // Generated by the same request and metadata fixture at 8f117d1.
        assertThat(submission.path("previewFingerprint").asText())
            .isEqualTo("d885d1aded7cd72462ae7291ac3937dee971ceb5793a5269271e0e00d3e12597");
        var source = create(submission).path("batchId").asText();
        assertThat(jdbc.queryForObject("SELECT REQUEST_HASH FROM TSS_BCOMP_BATCH_NEW", String.class))
            .isEqualTo("3c193c68e56d74d8c06016d3644e841bb9e160ead32735a313d741f83518ac18");
        assertThat(jdbc.queryForObject("SELECT CONFIGURATION_HASH FROM TSS_BCOMP_BATCH_ITEM_NEW", String.class))
            .isEqualTo("c0003f3f59cd18b170be06f3baba6f7695978dba713a369a1e34d873e4a13964");
        jdbc.update("UPDATE TSS_BCOMP_TASK_NEW SET TASK_STATE='4'");
        assertThat(preview(automatic(retry(source))).path("changedCount").asInt()).isZero();
        jdbc.update("UPDATE TSS_BCOMP_TABLE_SQL_NEW SET ORIG_DATABASE_ID=88,DEST_DATABASE_ID=NULL");

        var preview = preview(retry(source));
        assertThat(preview.path("changedCount").asInt()).isZero();
        assertThat(preview.path("items").get(0).has("configurationChangeUnknown")).isFalse();
        assertThat(create(submission.deepCopy().put("useConfigurationDatabases", false)).path("batchId").asText()).isEqualTo(source);
        assertThat(create(submission.deepCopy().putNull("useConfigurationDatabases")).path("batchId").asText()).isEqualTo(source);
    }

    @Test
    void connectionIdsRejectInvalidJsonNumbersAndCoercion() throws Exception {
        configurations(1);
        for (String side : new String[]{"originDatabaseId", "destinationDatabaseId"}) {
            for (String invalid : new String[]{"0", "-1", "1.5", "1.0", "1e0", "\"1\"", "9223372036854775808", "true"}) {
                var body = request("ALL");
                body.remove(side);
                String json = body.toString().replace("}", ",\"" + side + "\":" + invalid + "}");
                mvc.perform(post("/api/batches/preview").contentType(APPLICATION_JSON).content(json))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_BATCH_REQUEST"));
            }
        }
    }

    @Test
    void explicitConnectionsOverrideBrokenDefaultsAndAreSnapshottedForEveryTask() throws Exception {
        configurations(2);
        jdbc.update("UPDATE TSS_BCOMP_DATABASE_CONFIG_NEW SET DATABASE_URL='jdbc:opengauss://source/db' WHERE DATABASE_ID=1");
        jdbc.update("DELETE FROM TSS_BCOMP_DATABASE_CONFIG_NEW WHERE DATABASE_ID=2");
        var request = request("ALL").put("originDatabaseId", 3).put("destinationDatabaseId", 4);
        var preview = preview(request);
        assertThat(preview.path("readyCount").asInt()).isEqualTo(2);
        assertDatabaseContext(preview, 3, "SIT", 4, "UAT");
        var creation = submission(request, preview);
        var batch = create(creation);
        assertDatabaseContext(batch, 3, "SIT", 4, "UAT");
        assertThat(create(creation).path("batchId").asText()).isEqualTo(batch.path("batchId").asText());
        assertThat(count("TSS_BCOMP_BATCH_NEW")).isEqualTo(1);
        assertThat(jdbc.queryForList("""
            SELECT ORIGIN_DATABASE_ID,ORIGIN_DATABASE_NAME,DESTINATION_DATABASE_ID,DESTINATION_DATABASE_NAME
            FROM TSS_BCOMP_TASK_NEW
            """)).hasSize(2).allSatisfy(row -> {
                assertThat(row.get("ORIGIN_DATABASE_ID")).isEqualTo(3L);
                assertThat(row.get("ORIGIN_DATABASE_NAME")).isEqualTo("SIT");
                assertThat(row.get("DESTINATION_DATABASE_ID")).isEqualTo(4L);
                assertThat(row.get("DESTINATION_DATABASE_NAME")).isEqualTo("UAT");
            });
        assertThat(jdbc.queryForList("SELECT ORIG_DATABASE_ID FROM TSS_BCOMP_TABLE_SQL_NEW", Long.class))
            .containsExactly(1L, 1L);
        assertThat(jdbc.queryForList("SELECT DEST_DATABASE_ID FROM TSS_BCOMP_TABLE_SQL_NEW", Long.class))
            .containsExactly(2L, 2L);
        creation.put("originDatabaseId", 4);
        mvc.perform(post("/api/batches").contentType(APPLICATION_JSON).content(creation.toString()))
            .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("BATCH_REQUEST_CONFLICT"));
    }

    @Test
    void selectedBatchCanUseTheSameConnectionOnBothSides() throws Exception {
        configurations(2);
        var request = request("SELECTED").put("originDatabaseId", 3).put("destinationDatabaseId", 3);
        request.putArray("configurationIds").add(2);
        var preview = preview(request);
        assertDatabaseContext(preview, 3, "SIT", 3, "SIT");
        assertDatabaseContext(create(submission(request, preview)), 3, "SIT", 3, "SIT");
        assertThat(jdbc.queryForList("SELECT BCOMP_INDEX FROM TSS_BCOMP_TASK_NEW", Long.class)).containsExactly(2L);
    }

    @Test
    void chosenMissingOrInvalidConnectionsReturnSafeBatchErrors() throws Exception {
        configurations(1);
        previewError(request("ALL").put("destinationDatabaseId", 99), 422, "BATCH_DATABASE_NOT_FOUND");
        jdbc.update("UPDATE TSS_BCOMP_DATABASE_CONFIG_NEW SET DATABASE_URL='jdbc:postgresql://private-host/db?currentSchema=%20' WHERE DATABASE_ID=4");
        previewError(request("ALL").put("originDatabaseId", 3).put("destinationDatabaseId", 4), 422, "CURRENT_SCHEMA_REQUIRED");
        jdbc.update("UPDATE TSS_BCOMP_DATABASE_CONFIG_NEW SET DATABASE_USER=NULL WHERE DATABASE_ID=3");
        previewError(request("ALL").put("originDatabaseId", 3), 422, "CONFIGURATION_INCOMPLETE");
        assertThat(count("TSS_BCOMP_TASK_NEW")).isZero();
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"0", "2"})
    void missingPlaintextPasswordBlocksPreviewWhileAnEmptyPasswordCanBeQueued(String mode) throws Exception {
        configurations(1);
        var request = request("ALL").put("originDatabaseId", 3).put("destinationDatabaseId", 4);
        jdbc.update("""
            UPDATE TSS_BCOMP_DATABASE_CONFIG_NEW SET DATABASE_ENCRYPTION=?,DATABASE_PASSWORD=NULL WHERE DATABASE_ID=3
            """, mode);
        previewError(request, 422, "CONFIGURATION_INCOMPLETE");
        assertThat(count("TSS_BCOMP_TASK_NEW")).isZero();

        jdbc.update("UPDATE TSS_BCOMP_DATABASE_CONFIG_NEW SET DATABASE_PASSWORD='' WHERE DATABASE_ID=3");
        assertDatabaseContext(create(submission(request, preview(request))), 3, "SIT", 4, "UAT");
    }

    @ParameterizedTest
    @CsvSource({
        "cipher-secret,",
        ",MDEyMzQ1Njc4OWFiY2RlZg==",
        "' ',MDEyMzQ1Njc4OWFiY2RlZg==",
        "cipher-secret!,MDEyMzQ1Njc4OWFiY2RlZg==",
        "cGFzc3dvcmQ=,MDEyMzQ1Njc4OWFiY2RlZg==",
        "cGFzc3dvcmQ=,c2VjcmV0LWtleQ=="
    })
    void invalidEncryptedCredentialsBlockPreviewWithoutExposingMetadata(String ciphertext, String key) throws Exception {
        configurations(1);
        jdbc.update("""
            UPDATE TSS_BCOMP_DATABASE_CONFIG_NEW SET DATABASE_ENCRYPTION='1',DATABASE_PASSWORD=?,DATABASE_GENERATERKEY=?
            WHERE DATABASE_ID=3
            """, ciphertext, key);
        var response = previewError(request("ALL").put("originDatabaseId", 3), 422, "CONFIGURATION_INCOMPLETE");
        if (ciphertext != null && !ciphertext.isBlank()) assertThat(response).doesNotContain(ciphertext);
        if (key != null) assertThat(response).doesNotContain(key);
    }

    @Test
    void validEncryptedCredentialsAllowPreviewAndCredentialLossMakesCreationStale() throws Exception {
        configurations(1);
        String key = PasswordEncryption.generateKey();
        String ciphertext = PasswordEncryption.encrypt("encrypted-secret", key);
        jdbc.update("""
            UPDATE TSS_BCOMP_DATABASE_CONFIG_NEW SET DATABASE_ENCRYPTION='1',DATABASE_PASSWORD=?,DATABASE_GENERATERKEY=?
            WHERE DATABASE_ID=4
            """, ciphertext, key);
        var request = request("ALL").put("destinationDatabaseId", 4);
        var preview = preview(request);
        assertThat(preview.path("readyCount").asInt()).isEqualTo(1);
        assertThat(preview.toString()).doesNotContain(key, ciphertext, "encrypted-secret");

        jdbc.update("UPDATE TSS_BCOMP_DATABASE_CONFIG_NEW SET DATABASE_GENERATERKEY=NULL WHERE DATABASE_ID=4");
        stale(submission(request, preview));
        assertThat(count("TSS_BCOMP_TASK_NEW")).isZero();
    }

    @Test
    void changingConnectionSelectionOrChosenMetadataRequiresFreshPreview() throws Exception {
        configurations(1);
        var request = request("ALL").put("originDatabaseId", 3).put("destinationDatabaseId", 4);
        var initial = submission(request, preview(request));
        stale(initial.deepCopy().put("originDatabaseId", 4));
        jdbc.update("UPDATE TSS_BCOMP_DATABASE_CONFIG_NEW SET DATABASE_URL='jdbc:postgresql://moved/db?currentSchema=business' WHERE DATABASE_ID=3");
        stale(initial);
        var next = submission(request, preview(request));
        jdbc.update("UPDATE TSS_BCOMP_DATABASE_CONFIG_NEW SET DATABASE_PASSWORD='new-secret', DATABASE_GENERATERKEY='new-key' WHERE DATABASE_ID=4");
        stale(next);
        var finalSubmission = submission(request, preview(request));
        jdbc.update("UPDATE TSS_BCOMP_DATABASE_CONFIG_NEW SET DATABASE_PASSWORD='unselected-secret' WHERE DATABASE_ID=1");
        create(finalSubmission);
        assertThat(count("TSS_BCOMP_TASK_NEW")).isEqualTo(1);
    }

    @Test
    void removingOrInvalidatingAPreviewedConnectionRequiresFreshPreview() throws Exception {
        configurations(1);
        var request = request("ALL").put("originDatabaseId", 3).put("destinationDatabaseId", 4);
        var creation = submission(request, preview(request));
        jdbc.update("UPDATE TSS_BCOMP_DATABASE_CONFIG_NEW SET DATABASE_URL='jdbc:postgresql://sit/db' WHERE DATABASE_ID=3");
        stale(creation);
        jdbc.update("DELETE FROM TSS_BCOMP_DATABASE_CONFIG_NEW WHERE DATABASE_ID=4");
        stale(creation);
        assertThat(count("TSS_BCOMP_TASK_NEW")).isZero();
    }

    @Test
    void batchSummariesRequireCompleteUniformSnapshotsAndKeepOriginalNames() throws Exception {
        configurations(2);
        var request = request("ALL").put("originDatabaseId", 3).put("destinationDatabaseId", 4);
        var id = create(submission(request, preview(request))).path("batchId").asText();
        jdbc.update("UPDATE TSS_BCOMP_DATABASE_CONFIG_NEW SET DATABASE_NAME='Renamed' WHERE DATABASE_ID=3");
        mvc.perform(get("/api/batches")).andExpect(status().isOk())
            .andExpect(jsonPath("$.items[0].databaseContext.originDatabaseName").value("SIT"));
        jdbc.update("UPDATE TSS_BCOMP_TASK_NEW SET DESTINATION_DATABASE_ID=2 WHERE BCOMP_INDEX=2");
        assertMissingBatchContext(id);
        jdbc.update("UPDATE TSS_BCOMP_TASK_NEW SET DESTINATION_DATABASE_ID=4, ORIGIN_DATABASE_NAME='different' WHERE BCOMP_INDEX=2");
        assertMissingBatchContext(id);
        jdbc.update("UPDATE TSS_BCOMP_TASK_NEW SET ORIGIN_DATABASE_NAME=NULL WHERE BCOMP_INDEX=2");
        assertMissingBatchContext(id);
        jdbc.update("UPDATE TSS_BCOMP_TASK_NEW SET ORIGIN_DATABASE_ID=NULL,ORIGIN_DATABASE_NAME=NULL,DESTINATION_DATABASE_ID=NULL,DESTINATION_DATABASE_NAME=NULL");
        assertMissingBatchContext(id);
    }

    @Test
    void gdbBatchListingReturnsTheUniformTaskSnapshot() throws Exception {
        setup(false, MetadataDbType.GDB);
        configurations(2);
        var request = request("ALL").put("originDatabaseId", 3).put("destinationDatabaseId", 4);
        assertDatabaseContext(create(submission(request, preview(request))), 3, "SIT", 4, "UAT");
        mvc.perform(get("/api/batches")).andExpect(status().isOk())
            .andExpect(jsonPath("$.items[0].databaseContext.destinationDatabaseName").value("UAT"));
    }

    @Test
    void nameModePreviewIgnoresLegacyPositionsAndRejectsDuplicateNames() throws Exception {
        setup(true);
        configurations(1);
        jdbc.update("UPDATE TSS_BCOMP_FIELD_NEW SET FIELD_OLD_INDEX=NULL,FIELD_NEW_INDEX=37 WHERE BCOMP_INDEX=1");
        jdbc.update("INSERT INTO TSS_BCOMP_FIELD_NEW(BCOMP_INDEX,FIELD_NAME,FIELD_TYPE,FIELD_OLD_INDEX,FIELD_NEW_INDEX,FIELD_INDEX_FLAG) VALUES(1,'amount','2',0,37,'0')");
        assertThat(preview(request("ALL")).path("readyCount").asInt()).isEqualTo(1);
        jdbc.update("UPDATE TSS_BCOMP_FIELD_NEW SET FIELD_NAME='ID' WHERE FIELD_NAME='amount'");
        var invalid=preview(request("ALL"));
        assertThat(invalid.path("blockedCount").asInt()).isEqualTo(1);
        assertThat(invalid.path("items").get(0).path("issueCode").asText()).isEqualTo("DUPLICATE_FIELD_NAME");
    }

    @Test
    void allCreatesTwoHundredTasksBeyondUiPageSizeAndReplaysWithoutDuplicates() throws Exception {
        configurations(200);
        var request = request("ALL");
        var preview = preview(request);
        assertThat(preview.path("totalCount").asInt()).isEqualTo(200);
        assertThat(preview.path("readyCount").asInt()).isEqualTo(200);
        var submission = submission(request, preview);
        var batch = create(submission);
        assertThat(batch.path("waitingCount").asInt()).isEqualTo(200);
        assertThat(create(submission).path("batchId").asText()).isEqualTo(batch.path("batchId").asText());
        assertThat(count("TSS_BCOMP_TASK_NEW")).isEqualTo(200);
        assertThat(count("TSS_BCOMP_BATCH_NEW")).isEqualTo(1);
        mvc.perform(get("/api/batches/" + batch.path("batchId").asText() + "/tasks").param("page", "1").param("size", "100"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(200)).andExpect(jsonPath("$.items.length()").value(100));
        submission.put("taskBusinessDate", "20260923");
        mvc.perform(post("/api/batches").contentType(APPLICATION_JSON).content(submission.toString()))
            .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("BATCH_REQUEST_CONFLICT"));
    }

    @Test
    void invalidItemBlocksEntireBatchUntilExplicitlyExcluded() throws Exception {
        configurations(2);
        jdbc.update("UPDATE TSS_BCOMP_FIELD_NEW SET FIELD_INDEX_FLAG='0' WHERE BCOMP_INDEX=2");
        var request = request("ALL");
        var preview = preview(request);
        assertThat(preview.path("blockedCount").asInt()).isEqualTo(1);
        assertThat(preview.path("items").get(1).path("issueCode").asText()).isEqualTo("BUSINESS_KEY_REQUIRED");
        mvc.perform(post("/api/batches").contentType(APPLICATION_JSON).content(submission(request, preview).toString()))
            .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("BATCH_NOT_READY"));
        assertThat(count("TSS_BCOMP_TASK_NEW")).isZero();
        assertThat(count("TSS_BCOMP_BATCH_NEW")).isZero();
        request.putArray("excludedIds").add(2);
        create(submission(request, preview(request)));
        assertThat(count("TSS_BCOMP_TASK_NEW")).isEqualTo(1);
    }

    @Test
    void sqlConnectionAndSelectedSetChangesInvalidatePreview() throws Exception {
        configurations(1);
        var request = request("ALL");
        var original = submission(request, preview(request));
        jdbc.update("UPDATE TSS_BCOMP_TABLE_SQL_NEW SET ORIG_SQL='SELECT id FROM changed' WHERE BCOMP_INDEX=1");
        stale(original);
        var next = submission(request, preview(request));
        jdbc.update("UPDATE TSS_BCOMP_DATABASE_CONFIG_NEW SET DATABASE_PASSWORD='changed-secret' WHERE DATABASE_ID=1");
        stale(next);
        next = submission(request, preview(request));
        jdbc.update("UPDATE TSS_BCOMP_FIELD_NEW SET FIELD_TYPE='2' WHERE BCOMP_INDEX=1");
        stale(next);
        next = submission(request, preview(request));
        configuration(2);
        stale(next);
        assertThat(count("TSS_BCOMP_TASK_NEW")).isZero();
    }

    @Test
    void activeTaskAndCacheFailureCannotCreateAnotherBatch() throws Exception {
        configurations(1);
        var request = request("ALL");
        var submission = submission(request, preview(request));
        cacheFails.set(true);
        mvc.perform(post("/api/batches").contentType(APPLICATION_JSON).content(submission.toString()))
            .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("BATCH_CACHE_REFRESH_FAILED"));
        assertThat(count("TSS_BCOMP_BATCH_NEW")).isZero();
        cacheFails.set(false);
        create(submission);
        assertThat(preview(request).path("items").get(0).path("issueCode").asText()).isEqualTo("TASK_ALREADY_ACTIVE");
    }

    @Test
    void insertionFailureRollsBackBatchItemsAndAlreadyInsertedTasks() throws Exception {
        configurations(2);
        jdbc.execute("ALTER TABLE TSS_BCOMP_TASK_NEW ADD CONSTRAINT test_reject_second CHECK(BCOMP_INDEX<>2)");
        var request = request("ALL");
        mvc.perform(post("/api/batches").contentType(APPLICATION_JSON).content(submission(request, preview(request)).toString()))
            .andExpect(status().isInternalServerError());
        assertThat(count("TSS_BCOMP_BATCH_NEW")).isZero();
        assertThat(count("TSS_BCOMP_BATCH_ITEM_NEW")).isZero();
        assertThat(count("TSS_BCOMP_TASK_NEW")).isZero();
    }

    @Test
    void failedRerunPreservesDatesAndTimeNodeUsesCurrentConfigurationAndKeepsHistory() throws Exception {
        configurations(3);
        var request = request("ALL").put("verifyBusinessDate", "20260921").put("timeNode", "AM");
        var source = create(submission(request, preview(request))).path("batchId").asText();
        jdbc.update("UPDATE TSS_BCOMP_TASK_NEW SET TASK_STATE='4' WHERE BCOMP_INDEX IN(1,3)");
        jdbc.update("UPDATE TSS_BCOMP_TASK_NEW SET TASK_STATE='3',TASK_RESULT='1' WHERE BCOMP_INDEX=2");
        var unchanged = preview(retry(source));
        assertThat(unchanged.path("changedCount").asInt()).isZero();
        assertThat(unchanged.path("items").get(0).has("configurationChangeUnknown")).isFalse();
        jdbc.update("UPDATE TSS_BCOMP_CONF_NEW SET BCOMP_NAME='更新后的配置',BCOMP_TIME_NODE='PM' WHERE BCOMP_INDEX=1");
        jdbc.update("DELETE FROM TSS_BCOMP_CONF_NEW WHERE BCOMP_INDEX=3");
        var retry = retry(source).put("originDatabaseId", 3).put("destinationDatabaseId", 4);
        var preview = preview(retry);
        assertThat(preview.path("totalCount").asInt()).isEqualTo(2);
        assertThat(preview.path("items").get(0).path("configurationChanged").asBoolean()).isTrue();
        assertThat(preview.path("items").get(1).path("issueCode").asText()).isEqualTo("CONFIGURATION_NOT_FOUND");
        retry.putArray("excludedIds").add(3);
        var created = create(submission(retry, preview(retry)));
        assertDatabaseContext(created, 3, "SIT", 4, "UAT");
        var row = jdbc.queryForMap("SELECT * FROM TSS_BCOMP_TASK_NEW WHERE TASK_BATCH=?", created.path("batchId").asText());
        assertThat(row.get("BCOMP_INDEX")).isEqualTo(1L);
        assertThat(row.get("TASK_BUSI_DATE")).isEqualTo("20260922");
        assertThat(row.get("VERIFY_BUSINESS_DATE")).isEqualTo("20260921");
        assertThat(row.get("BCOMP_TIME_NODE")).isEqualTo("AM");
        assertThat(row.get("ORIGIN_DATABASE_ID")).isEqualTo(3L);
        assertThat(row.get("DESTINATION_DATABASE_ID")).isEqualTo(4L);
        mvc.perform(get("/api/batches/" + source + "/tasks").param("status", "FAILED"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(2))
            .andExpect(jsonPath("$.items[0].configurationName").value("配置1"))
            .andExpect(jsonPath("$.items[1].configurationName").value("配置3"));
        retry.put("taskBusinessDate", "20260923");
        mvc.perform(post("/api/batches/preview").contentType(APPLICATION_JSON).content(retry.toString()))
            .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_BATCH_REQUEST"));
    }

    @Test
    void retryOfPreUpgradeBatchRequiresExplicitConnectionsAndReportsUnknownConfigurationChanges() throws Exception {
        configurations(1);
        String id = "legacy-batch";
        // Generated by 8ab6318's joined configuration and field projection with the fixture above.
        String legacyConfigurationHash = "79e966a72cee51f377856a41339e996f6c64f70181152322d37906521e998a9b";
        jdbc.update("""
            INSERT INTO TSS_BCOMP_BATCH_NEW(BATCH_ID,REQUEST_ID,REQUEST_HASH,TASK_BUSI_DATE,VERIFY_BUSINESS_DATE,CREATED_AT,TOTAL_COUNT)
            VALUES (?,'legacy-request',?,'20260922','20260921','20260922120000',1)
            """, id, "a".repeat(64));
        jdbc.update("""
            INSERT INTO TSS_BCOMP_BATCH_ITEM_NEW(BATCH_ID,BCOMP_INDEX,CONFIGURATION_NAME,TIME_NODE,VERIFY_BUSINESS_DATE,CONFIGURATION_HASH)
            VALUES (?,1,'配置1','EOD','20260921',?)
            """, id, legacyConfigurationHash);
        jdbc.update("""
            INSERT INTO TSS_BCOMP_TASK_NEW(BCOMP_INDEX,TASK_BUSI_DATE,TASK_BATCH,BCOMP_TIME_NODE,VERIFY_BUSINESS_DATE,TASK_STATE)
            VALUES (1,'20260922',?,'EOD','20260921','4')
            """, id);
        var originalPair = preview(retry(id));
        assertThat(originalPair.path("changedCount").asInt()).isZero();
        assertThat(originalPair.path("items").get(0).path("configurationChanged").asBoolean()).isFalse();
        assertThat(originalPair.path("items").get(0).path("configurationChangeUnknown").asBoolean()).isTrue();
        var retry = retry(id);
        retry.remove(List.of("originDatabaseId", "destinationDatabaseId"));
        previewError(retry, 400, "BATCH_CONNECTIONS_REQUIRED");
        retry.put("originDatabaseId", 4).put("destinationDatabaseId", 3);
        assertDatabaseContext(create(submission(retry, preview(retry))), 4, "UAT", 3, "SIT");
    }

    @Test
    void summarySeparatesDifferenceFailureAndUnknownIncludingMissingTasks() throws Exception {
        configurations(6);
        var request = request("ALL");
        var id = create(submission(request, preview(request))).path("batchId").asText();
        jdbc.update("UPDATE TSS_BCOMP_TASK_NEW SET TASK_STATE='2' WHERE BCOMP_INDEX=2");
        jdbc.update("UPDATE TSS_BCOMP_TASK_NEW SET TASK_STATE='3',TASK_RESULT='2' WHERE BCOMP_INDEX=3");
        jdbc.update("UPDATE TSS_BCOMP_TASK_NEW SET TASK_STATE='3',TASK_RESULT='1' WHERE BCOMP_INDEX=4");
        jdbc.update("UPDATE TSS_BCOMP_TASK_NEW SET TASK_STATE='4' WHERE BCOMP_INDEX=5");
        jdbc.update("DELETE FROM TSS_BCOMP_TASK_NEW WHERE BCOMP_INDEX=6");
        mvc.perform(get("/api/batches/" + id)).andExpect(status().isOk())
            .andExpect(jsonPath("$.totalCount").value(6)).andExpect(jsonPath("$.waitingCount").value(1))
            .andExpect(jsonPath("$.runningCount").value(1)).andExpect(jsonPath("$.consistentCount").value(1))
            .andExpect(jsonPath("$.differenceCount").value(1)).andExpect(jsonPath("$.failedCount").value(1))
            .andExpect(jsonPath("$.otherCount").value(1)).andExpect(jsonPath("$.endedCount").value(3));
        assertMissingBatchContext(id);
        mvc.perform(get("/api/batches/" + id + "/tasks").param("status", "OTHER"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1)).andExpect(jsonPath("$.items[0].bcompIndex").value(6));
    }

    @Test
    void rejectsInvalidCalendarDateAndEmptyOrOversizedSelection() throws Exception {
        var request = request("ALL").put("taskBusinessDate", "20260230");
        mvc.perform(post("/api/batches/preview").contentType(APPLICATION_JSON).content(request.toString()))
            .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_BATCH_REQUEST"));
        mvc.perform(post("/api/batches/preview").contentType(APPLICATION_JSON).content(request("SELECTED").toString()))
            .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("EMPTY_BATCH"));
        request = request("SELECTED");
        var ids = request.putArray("configurationIds");
        for (int i=1;i<=5001;i++) ids.add(i);
        mvc.perform(post("/api/batches/preview").contentType(APPLICATION_JSON).content(request.toString()))
            .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("BATCH_TOO_LARGE"));
    }

    @Test
    void selectedScopeHonorsExplicitIdsAndChecksFieldPositions() throws Exception {
        configurations(3);
        var request = request("SELECTED");
        request.putArray("configurationIds").add(3).add(1);
        jdbc.update("UPDATE TSS_BCOMP_FIELD_NEW SET FIELD_OLD_INDEX=0 WHERE BCOMP_INDEX=3");
        var invalidField = preview(request);
        assertThat(invalidField.path("totalCount").asInt()).isEqualTo(2);
        assertThat(invalidField.path("items").get(1).path("issueCode").asText()).isEqualTo("INVALID_FIELD");
        request.putArray("excludedIds").add(3);
        create(submission(request, preview(request)));
        assertThat(jdbc.queryForList("SELECT BCOMP_INDEX FROM TSS_BCOMP_TASK_NEW", Long.class)).containsExactly(1L);
    }

    @Test
    void disappearingFailedSelectionRequiresFreshPreview() throws Exception {
        configurations(1);
        var request = request("ALL");
        var source = create(submission(request, preview(request))).path("batchId").asText();
        jdbc.update("UPDATE TSS_BCOMP_TASK_NEW SET TASK_STATE='4'");
        var retry = retry(source);
        var submission = submission(retry, preview(retry));
        jdbc.update("UPDATE TSS_BCOMP_TASK_NEW SET TASK_STATE='3',TASK_RESULT='1'");
        stale(submission);
        assertThat(count("TSS_BCOMP_BATCH_NEW")).isEqualTo(1);
        mvc.perform(post("/api/batches/preview").contentType(APPLICATION_JSON).content(retry.toString()))
            .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("EMPTY_BATCH"));
    }

    @Test
    void runtimeAndListExposeQueueSettingsAndStableBatchTotals() throws Exception {
        configurations(1);
        var request = request("ALL");
        create(submission(request, preview(request)));
        mvc.perform(get("/api/batches/runtime")).andExpect(status().isOk())
            .andExpect(jsonPath("$.tasksEnabled").value(true)).andExpect(jsonPath("$.concurrency").value(1))
            .andExpect(jsonPath("$.maxBatchSize").value(5000));
        mvc.perform(get("/api/batches")).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1))
            .andExpect(jsonPath("$.items[0].totalCount").value(1));
        mvc.perform(get("/api/batches").param("size", "101")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/batches/missing")).andExpect(status().isNotFound());
    }

    @Test
    void stoppingBatchCancelsOnlyActiveItemsAndIsIdempotent() throws Exception {
        configurations(3);
        var request = request("ALL");
        String batchId = create(submission(request, preview(request))).path("batchId").asText();
        var otherRequest = request("ALL").put("taskBusinessDate", "20260923");
        String otherBatchId = create(submission(otherRequest, preview(otherRequest))).path("batchId").asText();
        jdbc.update("UPDATE TSS_BCOMP_TASK_NEW SET TASK_STATE='2' WHERE BCOMP_INDEX=2 AND TASK_BATCH=?", batchId);
        jdbc.update("UPDATE TSS_BCOMP_TASK_NEW SET TASK_STATE='3',TASK_RESULT='2' WHERE BCOMP_INDEX=3 AND TASK_BATCH=?", batchId);

        for (int attempt=0; attempt<2; attempt++) {
            mvc.perform(post("/api/batches/" + batchId + "/cancel"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cancelledCount").value(2))
                .andExpect(jsonPath("$.consistentCount").value(1))
                .andExpect(jsonPath("$.endedCount").value(3));
        }
        assertThat(jdbc.queryForList("SELECT TASK_STATE FROM TSS_BCOMP_TASK_NEW WHERE TASK_BATCH=? ORDER BY BCOMP_INDEX", String.class, batchId))
            .containsExactly("5", "5", "3");
        assertThat(jdbc.queryForList("SELECT TASK_STATE FROM TSS_BCOMP_TASK_NEW WHERE TASK_BATCH=? ORDER BY BCOMP_INDEX", String.class, otherBatchId))
            .containsExactly("1", "1", "1");
        assertThat(cancelledBatch.get()).isEqualTo(batchId);
        mvc.perform(get("/api/batches/" + batchId + "/tasks").param("status", "CANCELLED"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(2));
        mvc.perform(get("/api/batches/" + batchId + "/tasks").param("status", "FAILED"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(0));
        mvc.perform(post("/api/batches/missing/cancel"))
            .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("BATCH_NOT_FOUND"));
    }

    @Test
    void importedAxonHashConfigurationWithoutDateModeCanStartAllTasks() throws Exception {
        try (var input = new ClassPathResource("axon-primary-key-hash-config.sql").getInputStream()) {
            mvc.perform(multipart("/api/configurations/import")
                    .file(new MockMultipartFile("file", "axon.sql", "text/plain", input)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.cacheRefreshed").value(true));
        }
        var request = request("ALL");
        var preview = preview(request);
        assertThat(preview.path("readyCount").asInt()).isEqualTo(1);
        assertThat(preview.path("items").get(0).path("timeNode").asText()).isEqualTo("3");
        create(submission(request, preview));
        var row = jdbc.queryForMap("SELECT * FROM TSS_BCOMP_TASK_NEW");
        assertThat(row.get("VERIFY_BUSINESS_DATE")).isEqualTo("20260922");
        assertThat(row.get("TASK_STATE")).isEqualTo("1");
    }

    @Test
    void malformedRequestsReturnActionableClientErrors() throws Exception {
        mvc.perform(post("/api/batches/preview").contentType(APPLICATION_JSON)
                .content("""
                    {"scope":"SELECTED","configurationIds":["invalid"],"taskBusinessDate":"20260922",
                     "originDatabaseId":1,"destinationDatabaseId":2}
                    """))
            .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_BATCH_REQUEST"));
        mvc.perform(get("/api/batches").param("page", "invalid"))
            .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_BATCH_REQUEST"));
    }

    @Test
    void identifierListsRequireJsonIntegersWithoutTruncationOrCoercion() throws Exception {
        configurations(2);
        for (String field : new String[]{"configurationIds", "excludedIds"}) {
            for (String value : new String[]{"1.5", "1.0", "1e0", "\"1\"", "9223372036854775808", "null", "true"}) {
                String scope = "configurationIds".equals(field) ? "SELECTED" : "ALL";
                String request = """
                    {"scope":"%s","taskBusinessDate":"20260922","originDatabaseId":1,"destinationDatabaseId":2,"%s":[%s]}
                    """.formatted(scope, field, value);
                mvc.perform(post("/api/batches/preview").contentType(APPLICATION_JSON).content(request))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_BATCH_REQUEST"));
            }
        }
        assertThat(count("TSS_BCOMP_TASK_NEW")).isZero();
    }

    private void stale(ObjectNode request) throws Exception {
        mvc.perform(post("/api/batches").contentType(APPLICATION_JSON).content(request.toString()))
            .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("BATCH_PREVIEW_STALE"));
    }

    @Test void changingTablePartitionLimitInvalidatesPreview() throws Exception {
        configurations(1);
        var request=request("ALL");
        var original=submission(request,preview(request));
        jdbc.update("UPDATE TSS_BCOMP_CONF_NEW SET BCOMP_MAX_PARTITION_NUM=128 WHERE BCOMP_INDEX=1");
        stale(original);
        assertThat(count("TSS_BCOMP_TASK_NEW")).isZero();
        create(submission(request,preview(request)));
    }

    @Test void previewRejectsCorruptPartitionLimitsAndAcceptsLegacyNull() throws Exception {
        configurations(1);
        jdbc.execute("ALTER TABLE TSS_BCOMP_CONF_NEW DROP COLUMN BCOMP_MAX_PARTITION_NUM");
        jdbc.execute("ALTER TABLE TSS_BCOMP_CONF_NEW ADD COLUMN BCOMP_MAX_PARTITION_NUM DECIMAL(30,1)");
        for(String value:new String[]{"0","257","-1","64.5","2147483648"}) {
            jdbc.update("UPDATE TSS_BCOMP_CONF_NEW SET BCOMP_MAX_PARTITION_NUM=?",new java.math.BigDecimal(value));
            var invalid=preview(request("ALL"));
            assertThat(invalid.path("blockedCount").asInt()).isEqualTo(1);
            assertThat(invalid.path("items").get(0).path("issueCode").asText()).isEqualTo("INVALID_MAX_PARTITION_NUM");
        }
        jdbc.update("UPDATE TSS_BCOMP_CONF_NEW SET BCOMP_MAX_PARTITION_NUM=NULL");
        assertThat(preview(request("ALL")).path("readyCount").asInt()).isEqualTo(1);
    }
    private String previewError(ObjectNode request, int expectedStatus, String code) throws Exception {
        var response = mvc.perform(post("/api/batches/preview").contentType(APPLICATION_JSON).content(request.toString()))
            .andExpect(status().is(expectedStatus)).andExpect(jsonPath("$.code").value(code))
            .andReturn().getResponse().getContentAsString();
        assertThat(response).doesNotContain("private-host", "secret", "jdbc:");
        return response;
    }

    private void assertMissingBatchContext(String batchId) throws Exception {
        mvc.perform(get("/api/batches/" + batchId)).andExpect(status().isOk())
            .andExpect(jsonPath("$.databaseContext").value(org.hamcrest.Matchers.nullValue()));
    }

    private static void assertDatabaseContext(JsonNode response, long originId, String originName,
                                              long destinationId, String destinationName) {
        var context = response.path("databaseContext");
        assertThat(context.path("originDatabaseId").asLong()).isEqualTo(originId);
        assertThat(context.path("originDatabaseName").asText()).isEqualTo(originName);
        assertThat(context.path("destinationDatabaseId").asLong()).isEqualTo(destinationId);
        assertThat(context.path("destinationDatabaseName").asText()).isEqualTo(destinationName);
        assertThat(response.toString()).doesNotContain("sit-secret", "uat-secret", "jdbc:");
    }

    private ObjectNode request(String scope) { return withConnections(scope).put("taskBusinessDate", "20260922"); }
    private ObjectNode retry(String source) { return withConnections("FAILED").put("sourceBatchId", source); }
    private ObjectNode automatic(ObjectNode request) {
        request.remove(List.of("originDatabaseId", "destinationDatabaseId"));
        return request.put("useConfigurationDatabases", true);
    }
    private void keepTwoConnections() {
        jdbc.update("DELETE FROM TSS_BCOMP_DATABASE_CONFIG_NEW WHERE DATABASE_ID>2");
    }
    private ObjectNode withConnections(String scope) {
        return mapper.createObjectNode().put("scope", scope).put("originDatabaseId", 1).put("destinationDatabaseId", 2);
    }
    private ObjectNode submission(ObjectNode request, JsonNode preview) {
        return request.deepCopy().put("requestId", UUID.randomUUID().toString()).put("previewFingerprint", preview.path("fingerprint").asText());
    }
    private JsonNode preview(ObjectNode request) throws Exception {
        return mapper.readTree(mvc.perform(post("/api/batches/preview").contentType(APPLICATION_JSON).content(request.toString()))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());
    }
    private JsonNode create(ObjectNode request) throws Exception {
        return mapper.readTree(mvc.perform(post("/api/batches").contentType(APPLICATION_JSON).content(request.toString()))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsByteArray());
    }
    private int count(String table) { return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class); }
    private void configurations(int count) { for (int i=1;i<=count;i++) configuration(i); }
    private void configuration(int id) {
        jdbc.update("INSERT INTO TSS_BCOMP_CONF_NEW(BCOMP_INDEX,BCOMP_NAME,BCOMP_TYPE,BCOMP_DATE_MODE,BCOMP_TIME_NODE,BCOMP_STATE,BCOMP_PARTITION_NUM) VALUES(?,?,'2','2','EOD','1',4)", id, "配置"+id);
        jdbc.update("INSERT INTO TSS_BCOMP_TABLE_SQL_NEW(BCOMP_INDEX,ORIG_DATABASE_ID,DEST_DATABASE_ID,ORIG_SQL,DEST_SQL) VALUES(?,1,2,'SELECT id FROM source','SELECT id FROM dest')", id);
        jdbc.update("INSERT INTO TSS_BCOMP_FIELD_NEW(BCOMP_INDEX,FIELD_NAME,FIELD_TYPE,FIELD_OLD_INDEX,FIELD_NEW_INDEX,FIELD_INDEX_FLAG,FIELD_PARTITION_FLAG,FIELD_IGNORE_FLAG) VALUES(?,'id','1',1,1,'1','0','0')", id);
    }
}
