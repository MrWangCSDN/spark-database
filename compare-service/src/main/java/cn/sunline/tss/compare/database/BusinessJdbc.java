package cn.sunline.tss.compare.database;

import cn.sunline.tss.compare.Database;

import java.sql.Connection;
import java.sql.Driver;
import java.sql.SQLException;
import java.util.Locale;
import java.util.Properties;

/** Open the saved driver explicitly. Some deployed drivers accept the same JDBC URL. */
public final class BusinessJdbc {
    private BusinessJdbc() {}

    public static Connection open(Database database) throws Exception {
        Class<?> driverClass = Class.forName(database.driver());
        if (!Driver.class.isAssignableFrom(driverClass)) throw new SQLException("Unsupported JDBC driver");
        var driver = (Driver)driverClass.getDeclaredConstructor().newInstance();
        var connection = driver.connect(database.url(),connectionProperties(database));
        if (connection==null) throw new SQLException("JDBC driver did not accept its endpoint");
        return connection;
    }

    private static Properties connectionProperties(Database database) throws Exception {
        var properties = new Properties();
        properties.setProperty("user",database.user());
        String password = database.plaintextPassword();
        if (password!=null) properties.setProperty("password",password);
        String url=database.url().toLowerCase(Locale.ROOT);
        if (url.startsWith("jdbc:postgresql:") || url.startsWith("jdbc:opengauss:") || url.startsWith("jdbc:gaussdb:")) {
            properties.setProperty("connectTimeout","5");
            properties.setProperty("socketTimeout","10");
            properties.setProperty("cancelSignalTimeout","3");
        } else if (url.startsWith("jdbc:mysql:") || url.startsWith("jdbc:gdb:") || url.startsWith("jdbc:gbase:")
            || url.startsWith("jdbc:mariadb:")) {
            properties.setProperty("connectTimeout","5000");
            properties.setProperty("socketTimeout","10000");
            properties.setProperty("useCursorFetch","true");
            properties.setProperty("allowMultiQueries","false");
        } else if (url.startsWith("jdbc:oracle:")) {
            properties.setProperty("oracle.net.CONNECT_TIMEOUT","5000");
            properties.setProperty("oracle.jdbc.ReadTimeout","10000");
        }
        return properties;
    }
}
