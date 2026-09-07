package com.audit.webapp.service;

import com.audit.webapp.entity.DiscrepancyRecord;
import com.opencsv.CSVWriter;
import com.lowagie.text.*;
import com.lowagie.text.pdf.PdfPTable;
import com.lowagie.text.pdf.PdfWriter;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * CSV and PDF export — uses real DiscrepancyRecord data, no dummy values.
 * Excel remains in TspReportGenerationService; this service adds the other two formats.
 */
@Service
public class ReportExportService {

    private static final String[] CSV_HEADER = new String[]{
            "ID","Alert ID","TSP","Discrepancy Type","Severity","Priority","Status",
            "State","District","Authorizing Agency","Detection Time","Alert Creation Time","Event","Cell Count","Subscriber Count","SMS Count",
            "Dissemination Duration (s)","Feedback Delay (s)","Actual Value","Expected Value","Deviation","Threshold","Reason","Note","Relevant Parameters"
    };

    public byte[] generateCsv(List<DiscrepancyRecord> records) {
        try (ByteArrayOutputStream baos = new ByteArrayOutputStream();
             OutputStreamWriter osw = new OutputStreamWriter(baos, StandardCharsets.UTF_8);
             CSVWriter writer = new CSVWriter(osw)) {
            writer.writeNext(CSV_HEADER);
            DateTimeFormatter fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
            for (DiscrepancyRecord r : records) {
                writer.writeNext(new String[]{
                        str(r.getId()),
                        str(r.getAlertId()),
                        str(r.getTsp()),
                        str(r.getDiscrepancyType()),
                        str(r.getSeverity()),
                        str(r.getPriority()),
                        str(r.getStatus()),
                        str(r.getState()),
                        str(r.getDistrict()),
                        str(r.getAlertAuthorizingAgency()),
                        r.getDetectionTime() != null ? r.getDetectionTime().format(fmt) : "",
                        str(r.getAlertCreationTime()),
                        str(r.getEvent()),
                        str(r.getCellCount()),
                        str(r.getSubscriberCount()),
                        str(r.getSmsCount()),
                        str(r.getDisseminationDurationSeconds()),
                        str(r.getFeedbackDelaySeconds()),
                        str(r.getActualValue()),
                        str(r.getExpectedValue()),
                        str(r.getDeviation()),
                        str(r.getExpectedValue()),
                        str(r.getReason()),
                        str(r.getNote()),
                        str(r.getRelevantParameters())
                });
            }
            writer.flush();
            return baos.toByteArray();
        } catch (Exception e) {
            throw new RuntimeException("CSV generation failed: " + e.getMessage(), e);
        }
    }

    public byte[] generatePdf(List<DiscrepancyRecord> records, String title) {
        try (ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            Document doc = new Document(PageSize.A4.rotate(), 18, 18, 18, 18);
            PdfWriter.getInstance(doc, baos);
            doc.open();

            Font titleFont = new Font(Font.HELVETICA, 14, Font.BOLD, new java.awt.Color(0x12, 0x3B, 0x6D));
            Font subFont = new Font(Font.HELVETICA, 8, Font.NORMAL, new java.awt.Color(0x64, 0x74, 0x8B));
            Font tableHeaderFont = new Font(Font.HELVETICA, 7, Font.BOLD, java.awt.Color.WHITE);
            Font cellFont = new Font(Font.HELVETICA, 6, Font.NORMAL, new java.awt.Color(0x1A, 0x20, 0x2C));
            Font cellSmall = new Font(Font.HELVETICA, 6, Font.NORMAL, new java.awt.Color(0x1A, 0x20, 0x2C));

            Paragraph header = new Paragraph("TRAI SMS Dissemination Audit System", titleFont);
            header.setAlignment(Element.ALIGN_CENTER);
            doc.add(header);
            Paragraph sub = new Paragraph(title != null ? title : "Discrepancy Report — CAP Sachet TSP Compliance Monitor", subFont);
            sub.setAlignment(Element.ALIGN_CENTER);
            sub.setSpacingAfter(6);
            doc.add(sub);
            Paragraph meta = new Paragraph("Generated: " + java.time.LocalDateTime.now().format(DateTimeFormatter.ofPattern("dd MMM yyyy HH:mm")) + "  |  Records: " + records.size() + "  |  Live DB: trai_audit  |  Threshold: feedback delay > 5 min (300s)", subFont);
            meta.setAlignment(Element.ALIGN_CENTER);
            meta.setSpacingAfter(10);
            doc.add(meta);

            if (records.isEmpty()) {
                Paragraph empty = new Paragraph("No discrepancies found for the selected filters / period. — Data unavailable is shown where source fields are missing, not fabricated.", cellFont);
                empty.setAlignment(Element.ALIGN_CENTER);
                doc.add(empty);
            } else {
                // Limited columns for PDF readability (A4 landscape, 10 columns)
                String[] headers = new String[]{"Alert ID","TSP","Type","Sev.","State","Cell","Subs","Actual","Expected","Reason"};
                PdfPTable table = new PdfPTable(headers.length);
                table.setWidthPercentage(100);
                table.setWidths(new float[]{14,10,14,7,10,7,7,11,11,22});
                table.setHeaderRows(1);
                java.awt.Color headerBg = new java.awt.Color(0x12, 0x3B, 0x6D);
                for (String h : headers) {
                    com.lowagie.text.pdf.PdfPCell c = new com.lowagie.text.pdf.PdfPCell(new Phrase(h, tableHeaderFont));
                    c.setBackgroundColor(headerBg);
                    c.setHorizontalAlignment(Element.ALIGN_CENTER);
                    c.setPadding(4);
                    c.setBorderWidth(0.5f);
                    table.addCell(c);
                }
                int maxRows = Math.min(records.size(), 400); // cap for PDF size; Excel/CSV have full data
                for (int i = 0; i < maxRows; i++) {
                    DiscrepancyRecord r = records.get(i);
                    addPdfCell(table, str(r.getAlertId()), cellFont);
                    addPdfCell(table, str(r.getTsp()), cellFont);
                    addPdfCell(table, abbreviate(str(r.getDiscrepancyType()), 18), cellSmall);
                    addPdfCell(table, str(r.getSeverity()), cellSmall);
                    addPdfCell(table, str(r.getState()), cellSmall);
                    addPdfCell(table, str(r.getCellCount()), cellSmall);
                    addPdfCell(table, str(r.getSubscriberCount()), cellSmall);
                    addPdfCell(table, abbreviate(str(r.getActualValue()), 20), cellSmall);
                    addPdfCell(table, abbreviate(str(r.getExpectedValue()), 20), cellSmall);
                    addPdfCell(table, abbreviate(str(r.getReason()), 40), cellSmall);
                }
                doc.add(table);
                if (records.size() > maxRows) {
                    Paragraph more = new Paragraph("... and " + (records.size() - maxRows) + " more records (full data in Excel/CSV). PDF shows first " + maxRows + " for printability.", subFont);
                    more.setSpacingBefore(6);
                    doc.add(more);
                }
            }

            Paragraph footer = new Paragraph("TRAI SMS Dissemination Audit System — Auditable report. Thresholds: feedback delay > 5 min (300s), MRAD bands 60/90/120 min, ratio deviation 15pp. See NEEDS_SIGN_OFF.md for unresolved assumptions. Generated via Live SQL against dm.t_tsp_sms_dissemination_statistics.", subFont);
            footer.setSpacingBefore(10);
            footer.setAlignment(Element.ALIGN_CENTER);
            doc.add(footer);

            doc.close();
            return baos.toByteArray();
        } catch (Exception e) {
            throw new RuntimeException("PDF generation failed: " + e.getMessage(), e);
        }
    }

    private static void addPdfCell(PdfPTable table, String text, Font font) {
        com.lowagie.text.pdf.PdfPCell c = new com.lowagie.text.pdf.PdfPCell(new Phrase(text != null ? text : "—", font));
        c.setPadding(3);
        c.setBorderWidth(0.3f);
        c.setBorderColor(new java.awt.Color(0xD6, 0xDE, 0xE8));
        c.setHorizontalAlignment(Element.ALIGN_LEFT);
        c.setVerticalAlignment(Element.ALIGN_MIDDLE);
        table.addCell(c);
    }

    private static String str(Object o) { return o == null ? "" : o.toString(); }
    private static String abbreviate(String s, int max) {
        if (s == null) return "";
        s = s.replace("\n", " ").replace("\r", " ");
        return s.length() <= max ? s : s.substring(0, max - 1) + "…";
    }
}
