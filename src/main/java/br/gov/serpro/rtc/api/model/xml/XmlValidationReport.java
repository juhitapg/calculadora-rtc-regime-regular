package br.gov.serpro.rtc.api.model.xml;

import java.util.List;

public record XmlValidationReport(
        String xml,
        boolean schemaValid,
        boolean businessChecksPerformed,
        List<String> messages,
        List<XmlValidationIssue> issues) {

    public record XmlValidationIssue(int line, String severity, String message) {
    }
}
