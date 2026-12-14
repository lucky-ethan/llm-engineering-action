package local.assistant;

import org.apache.commons.csv.CSVFormat;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.ss.usermodel.*;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.zip.*;

/** Convert to a deterministic text representation before committing the document or scheduling vectors. */
final class DocumentParser {
    static final int MAX_FILE = 10 * KnowledgeBase.MIB;
    private static final int MAX_ROWS = 3000;
    private final boolean html;
    private final StringBuilder text = new StringBuilder();
    private int rows;

    private DocumentParser(boolean html) { this.html = html; }

    static String check(String name, byte[] bytes, String layout) {
        String label = Library.label(name);
        if (!label.toLowerCase(Locale.ROOT).matches(".*\\.(txt|md|pdf|xlsx?|csv)$"))
            throw new IllegalArgumentException("支持 Markdown、TXT、PDF、Excel 和 CSV。");
        if (!"pairs".equals(layout) && !"html".equals(layout)) throw new IllegalArgumentException("请选择有效的表格模式。");
        if (bytes == null || bytes.length == 0 || bytes.length > MAX_FILE) throw new IllegalArgumentException("导入文件须在 1 B～10 MiB 之间。");
        if (SegmentStore.supported(label) && bytes.length > KnowledgeBase.MIB) throw new IllegalArgumentException("文本文件上限为 1 MiB。");
        return label;
    }

    static byte[] parse(String name, byte[] data, String layout) {
        var parser = new DocumentParser("html".equals(layout));
        String filename = check(name, data, layout).toLowerCase(Locale.ROOT);
        try {
            boolean zip = data.length >= 4 && data[0] == 80 && data[1] == 75 && data[2] == 3 && data[3] == 4;
            boolean ole = data.length >= 8 && HexFormat.of().formatHex(data,0,8).equals("d0cf11e0a1b11ae1");
            if (data.length >= 5 && new String(data,0,5, StandardCharsets.US_ASCII).equals("%PDF-")) parser.pdf(data);
            else if (ole || zip) {
                if (zip) validateZip(data);
                parser.excel(data);
            } else if (filename.endsWith(".csv")) parser.csv(data);
            else if (SegmentStore.supported(filename)) { KnowledgeBase.decode(data); return data; }
            else throw new IllegalArgumentException("文件内容与 PDF 或 Excel 格式不符。");
            byte[] plain = parser.text.toString().strip().getBytes(StandardCharsets.UTF_8);
            if (plain.length == 0) throw new IllegalArgumentException("未提取到正文，请先对扫描件做 OCR，或检查表格数据。");
            if (plain.length > KnowledgeBase.MIB) throw new IllegalArgumentException("转换后的正文超过 1 MiB，请拆分后上传。");
            KnowledgeBase.decode(plain);
            return plain;
        } catch (IllegalArgumentException e) {
            if (e.getMessage() != null && e.getMessage().matches("^[\\p{IsHan}].*")) throw e;
            throw new IllegalArgumentException("文件解析失败，请检查格式、编码和加密状态。");
        } catch (IOException | RuntimeException e) {
            throw new IllegalArgumentException("文件解析失败，请检查格式、编码和加密状态。");
        }
    }

    private static void validateZip(byte[] bytes) throws IOException {
        byte[] buf = new byte[8192];
        long size = 0;
        int entries = 0;
        try (var archive = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            while (archive.getNextEntry() != null) {
                if (++entries > 1000) throw new IllegalArgumentException("压缩包条目过多。");
                int n;
                while ((n = archive.read(buf)) >= 0) {
                    size += n;
                    if (size > 32L * KnowledgeBase.MIB) throw new IllegalArgumentException("表格解压后超过 32 MiB。");
                }
            }
        }
    }

    private void pdf(byte[] bytes) throws IOException {
        try (var pdf = Loader.loadPDF(bytes)) {
            if (pdf.isEncrypted() || pdf.getNumberOfPages() > 180)
                throw new IllegalArgumentException("请上传未加密、最多 180 页的 PDF。");
            var reader = new PDFTextStripper();
            reader.setSortByPosition(true);
            for (int i=1; i<=pdf.getNumberOfPages(); i++) {
                reader.setStartPage(i);
                reader.setEndPage(i);
                String page = reader.getText(pdf).strip().replace("\u0000","");
                if (!page.isBlank()) append("# 第 " + i + " 页\n" + page + "\n\n");
            }
        }
    }

    private void excel(byte[] bytes) throws IOException {
        try (var book = WorkbookFactory.create(new ByteArrayInputStream(bytes))) {
            var formatter = new DataFormatter(Locale.CHINA);
            formatter.setUseCachedValuesForFormulaCells(true);
            for (var sheet : book) {
                if (book.isSheetHidden(book.getSheetIndex(sheet)) || book.isSheetVeryHidden(book.getSheetIndex(sheet))) continue;
                List<String> header = null;
                for (var row : sheet) {
                    if (row.getZeroHeight()) continue;
                    int count = row.getLastCellNum();
                    if (count > 128) throw new IllegalArgumentException("表格最多 128 列。");
                    List<String> fields = new ArrayList<>();
                    for (int i = 0; i < count; i++) fields.add(formatter.formatCellValue(row.getCell(i)));
                    if (fields.stream().allMatch(String::isBlank)) continue;
                    if (header == null) header=fields;
                    else tableRow(sheet.getSheetName(), row.getRowNum()+1, header, fields);
                }
            }
        }
    }

    private void csv(byte[] bytes) throws IOException {
        try (var input = new InputStreamReader(new ByteArrayInputStream(bytes),StandardCharsets.UTF_8.newDecoder());
             var csv = CSVFormat.DEFAULT.parse(input)) {
            List<String> headers = null;
            for (var record : csv) {
                if (record.size()>128) throw new IllegalArgumentException("表格最多 128 列。");
                if (headers == null) {
                    headers=new ArrayList<>(record.toList());
                    headers.set(0,headers.getFirst().replaceFirst("^\\uFEFF",""));
                }
                else tableRow("CSV",record.getRecordNumber(),headers,record.toList());
            }
        }
    }

    private void append(String part) {
        if (text.length()+part.length()>KnowledgeBase.MIB) throw new IllegalArgumentException("正文过长，请拆分后上传。");
        text.append(part);
    }

    private String cell(String text) {
        text=text.strip().replaceAll("\\s+"," ");
        if (!html) return text;
        return text.replace("&","&amp;").replace("<","&lt;").replace(">","&gt;").replace("\"","&quot;");
    }

    private void tableRow(String sheet, long index, List<String> header, List<String> data) {
        if (++rows > MAX_ROWS) throw new IllegalArgumentException("表格最多 3000 行数据。");
        var fields = new StringJoiner("，");
        var labels = new StringBuilder();
        var values = new StringBuilder();
        for (int i=0; i<Math.max(header.size(),data.size()); i++) {
            String h = i<header.size() ? cell(header.get(i)) : "";
            if (h.isBlank()) h="列"+(i+1);
            String v = i<data.size() ? cell(data.get(i)) : "";
            if (html) {
                labels.append("<th>").append(h).append("</th>");
                values.append("<td>").append(v).append("</td>");
            } else if (!v.isBlank()) fields.add(h + "为" + v);
        }
        String row = html ? "<table><tr>"+labels+"</tr><tr>"+values+"</tr></table>" : fields.toString();
        if (row.isBlank()) return;
        if (row.length()>1450) throw new IllegalArgumentException("第 "+index+" 行超过 1450 字符，请减少列数，避免截断。");
        // A complete Markdown section per row, fenced only if necessary to keep the child whole.
        if (row.length()>470 || row.startsWith("#") || row.startsWith("~~~") || row.startsWith("```"))
            row = "~~~table\n" + row + "\n~~~";
        append("# " + cell(sheet) + " · 第 "+index+" 行\n"+row+"\n\n");
    }
}
