package cn.sunline.tss.compare.result;

import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream;
import org.apache.poi.ss.SpreadsheetVersion;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

import java.io.IOException;
import java.io.OutputStream;
import java.util.zip.Deflater;

/** Repetitive SQL can exceed POI's default inflate-ratio limit when the export is reopened. */
final class RuleWorkbookZip extends ZipArchiveOutputStream {
    RuleWorkbookZip(OutputStream out) { super(out); }

    static boolean needed(XSSFWorkbook book) {
        if (book.getSheet("规则命中")==null) return false;
        // The ratio check covers the entire shared-string table, including different single-cell rules.
        var strings=book.getSharedStringSource();
        int remaining=SpreadsheetVersion.EXCEL2007.getMaxTextLength();
        for (int i=0;i<strings.getUniqueCount();i++) {
            remaining-=strings.getItemAt(i).length();
            if (remaining<=0) return true;
        }
        return false;
    }

    @Override public void putArchiveEntry(ZipArchiveEntry entry) throws IOException {
        // Avoid back-references only for the shared text. Keep sample sheets compressed normally.
        def.setStrategy("xl/sharedStrings.xml".equals(entry.getName())
            ? Deflater.HUFFMAN_ONLY : Deflater.DEFAULT_STRATEGY);
        super.putArchiveEntry(entry);
    }
}
