package local.assistant;

import org.apache.pdfbox.pdmodel.*;
import org.apache.pdfbox.pdmodel.encryption.*;
import org.apache.pdfbox.pdmodel.font.*;
import org.apache.poi.hssf.usermodel.HSSFWorkbook;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import java.io.*;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class DocumentParserTest {
    private String parse(String name,byte[] data,String mode) {
        return new String(DocumentParser.parse(name,data,mode),UTF_8);
    }

    @Test void bothExcelContainersUseOnlyVisibleSheetsAndRetainZeroAndFalse() throws Exception {
        for (int i=0;i<2;i++) {
            try (Workbook book=i==0?new XSSFWorkbook():new HSSFWorkbook()) {
                var tab=book.createSheet("资料");
                var headings=tab.createRow(0);
                headings.createCell(0).setCellValue("城市");
                headings.createCell(1).setCellValue("金额");
                headings.createCell(2).setCellValue("已审批");
                var row=tab.createRow(1);
                row.createCell(0).setCellValue("杭州 & <酒店>");
                row.createCell(1).setCellValue(0);
                row.createCell(2).setCellValue(false);
                row.createCell(3).setCellValue("无列名");
                row.createCell(4).setCellFormula("1+1");
                row.getCell(4).setCellValue(2);
                var hidden=tab.createRow(2);
                hidden.createCell(0).setCellValue("隐藏一行");hidden.setZeroHeight(true);
                var other=book.createSheet("不公开");
                other.createRow(0).createCell(0).setCellValue("人员");
                other.createRow(1).createCell(0).setCellValue("隐藏名单");
                book.setSheetHidden(1,true);
                var bytes=new ByteArrayOutputStream();
                book.write(bytes);
                // File magic has priority over an accidentally swapped spreadsheet suffix.
                String filename=i==0?"费用.xls":"费用.xlsx";
                var pairs=parse(filename,bytes.toByteArray(),"pairs");
                assertTrue(pairs.contains("资料 · 第 2 行"),pairs);
                assertTrue(pairs.contains("金额为0") && pairs.contains("已审批为FALSE"),pairs);
                assertTrue(pairs.contains("列4为无列名") && pairs.contains("列5为2"),pairs);
                assertFalse(pairs.contains("隐藏"));
                assertFalse(pairs.contains("1+1"));
                var html=parse(filename,bytes.toByteArray(),"html");
                assertTrue(html.contains("<th>金额</th>") && html.contains("<td>0</td>"));
                assertTrue(html.contains("杭州 &amp; &lt;酒店&gt;"));
                assertFalse(html.contains("<酒店>"));
            }
        }
    }

    @Test void csvHandlesQuotedNewlinesAndPreservesHeader() {
        var data="\uFEFF名称,地区,餐补\r\n\"A,\nB\",浙江,0\r\nC,上海,100\r\n".getBytes(UTF_8);
        var result=parse("标准.CSV",data,"pairs");
        assertTrue(result.contains("名称为A, B，地区为浙江，餐补为0"),result);
        assertTrue(result.contains("第 3 行") && !result.contains("\uFEFF"));
        assertThrows(IllegalArgumentException.class,()->parse("x.csv",new byte[]{-1,-3},"pairs"));
        assertThrows(IllegalArgumentException.class,()->parse("x.csv",("列\n"+"甲\n".repeat(3001)).getBytes(UTF_8),"pairs"));
        assertThrows(IllegalArgumentException.class,()->parse("x.csv",("列\n"+"字".repeat(1451)).getBytes(UTF_8),"html"));
        assertThrows(IllegalArgumentException.class,()->parse("x.csv",data,"unknown"));
        assertThrows(IllegalArgumentException.class,()->parse("../x.csv",data,"pairs"));
    }

    private byte[] pdf(boolean text,boolean encrypted) throws IOException {
        try (var doc=new PDDocument();var bytes=new ByteArrayOutputStream()) {
            for (int page=1;page<=2;page++) {
                var sheet=new PDPage();
                doc.addPage(sheet);
                if (text) try (var stream=new PDPageContentStream(doc,sheet)) {
                    stream.beginText();
                    stream.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA),12);
                    stream.newLineAtOffset(40,700);
                    stream.showText("Policy section "+page);
                    stream.endText();
                }
            }
            if (encrypted) doc.protect(new StandardProtectionPolicy("owner-pass","test-pass",new AccessPermission()));
            doc.save(bytes);
            return bytes.toByteArray();
        }
    }

    @Test void pdfRetainsPageOriginsAndRejectsEmptyOrProtectedFiles() throws Exception {
        String result=parse("travel.pdf",pdf(true,false),"pairs");
        assertTrue(result.contains("第 1 页\nPolicy section 1"),result);
        assertTrue(result.contains("第 2 页\nPolicy section 2"),result);
        assertTrue(assertThrows(IllegalArgumentException.class,()->parse("empty.pdf",pdf(false,false),"pairs"))
                .getMessage().contains("OCR"));
        assertThrows(IllegalArgumentException.class,()->parse("locked.pdf",pdf(true,true),"pairs"));
        assertThrows(IllegalArgumentException.class,()->parse("broken.pdf","bad file".getBytes(UTF_8),"pairs"));
    }
}
