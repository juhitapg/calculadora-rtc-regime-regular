package br.gov.serpro.rtc.domain.service.xml;

import static javax.xml.XMLConstants.ACCESS_EXTERNAL_DTD;
import static javax.xml.XMLConstants.ACCESS_EXTERNAL_SCHEMA;
import static javax.xml.XMLConstants.ACCESS_EXTERNAL_STYLESHEET;
import static javax.xml.XMLConstants.FEATURE_SECURE_PROCESSING;

import java.io.IOException;
import java.io.StringReader;
import java.io.StringWriter;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import javax.xml.transform.OutputKeys;
import javax.xml.transform.TransformerException;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import javax.xml.transform.stream.StreamSource;
import javax.xml.validation.Schema;
import javax.xml.validation.Validator;

import org.springframework.stereotype.Service;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.xml.sax.Attributes;
import org.xml.sax.ErrorHandler;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;
import org.xml.sax.helpers.DefaultHandler;

import br.gov.serpro.rtc.api.model.input.CompraGovernamentalInput;
import br.gov.serpro.rtc.api.model.input.ImpostoSeletivoInput;
import br.gov.serpro.rtc.api.model.input.ItemOperacaoInput;
import br.gov.serpro.rtc.api.model.input.OperacaoInput;
import br.gov.serpro.rtc.api.model.input.basecalculo.ComponentesBaseCalculoInput;
import br.gov.serpro.rtc.api.model.input.calculadora.enumeration.TipoEnteGovernamental;
import br.gov.serpro.rtc.api.model.input.calculadora.enumeration.TipoOperacaoGovernamental;
import br.gov.serpro.rtc.api.model.roc.ROCDomain;
import br.gov.serpro.rtc.api.model.xml.XmlValidationReport;
import br.gov.serpro.rtc.api.model.xml.XmlValidationReport.XmlValidationIssue;
import br.gov.serpro.rtc.api.model.xml.enumeration.TipoDocumento;
import br.gov.serpro.rtc.api.model.xml.enumeration.TipoXml;
import br.gov.serpro.rtc.core.util.XmlUtil;
import br.gov.serpro.rtc.domain.service.CalculadoraService;
import jakarta.xml.bind.JAXBException;
import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class XmlValidationReportService {

    private static final String VALID = "valid";
    private static final String INVALID = "invalid";
    private static final String UNVERIFIED = "unverified";

    private final XmlUtil xmlUtil;
    private final CalculadoraService calculadoraService;
    private final XmlService xmlService;

    public XmlValidationReport validate(String xml, TipoDocumento tipo, TipoXml subtipo) {
        List<String> messages = new ArrayList<>();
        List<XmlValidationIssue> issues = new ArrayList<>();
        String formattedXml;
        Document document;
        try {
            document = parse(xml);
            formattedXml = format(document);
            document = parse(formattedXml);
        } catch (ParserConfigurationException | SAXException | IOException | TransformerException e) {
            messages.add("The XML could not be parsed safely: " + e.getMessage());
            return new XmlValidationReport(xml, false, false, List.copyOf(messages),
                    List.of(new XmlValidationIssue(parseLine(e), INVALID, messages.getFirst())));
        }

        LineLocator lineLocator;
        try {
            lineLocator = locateLines(formattedXml);
        } catch (ParserConfigurationException | SAXException | IOException e) {
            throw new IllegalStateException("Could not locate XML lines after formatting", e);
        }

        List<XmlValidationIssue> schemaIssues = new ArrayList<>();
        try {
            Schema schema = xmlUtil.getSchema(tipo, subtipo);
            Validator validator = schema.newValidator();
            validator.setErrorHandler(new ErrorHandler() {
                @Override
                public void warning(SAXParseException exception) {
                    schemaIssues.add(issue(exception, "warning"));
                }

                @Override
                public void error(SAXParseException exception) {
                    schemaIssues.add(issue(exception, INVALID));
                }

                @Override
                public void fatalError(SAXParseException exception) {
                    schemaIssues.add(issue(exception, INVALID));
                }

                private XmlValidationIssue issue(SAXParseException exception, String severity) {
                    return new XmlValidationIssue(exception.getLineNumber(), severity,
                            "XML schema: " + exception.getMessage());
                }
            });
            validator.validate(new StreamSource(new StringReader(formattedXml)));
        } catch (SAXException | IOException e) {
            if (schemaIssues.isEmpty()) {
                schemaIssues.add(new XmlValidationIssue(parseLine(e), INVALID,
                        "XML schema validation failed: " + e.getMessage()));
            }
        }

        issues.addAll(schemaIssues);
        boolean schemaValid = schemaIssues.stream().noneMatch(issue -> INVALID.equals(issue.severity()));
        if (!schemaValid) {
            messages.add("Schema errors were found. Business checks were not run.");
            return report(formattedXml, false, false, messages, issues, lineLocator);
        }

        if (tipo != TipoDocumento.NFE) {
            messages.add("Business recalculation is currently available for NFe documents only.");
            return report(formattedXml, true, false, messages, issues, lineLocator);
        }

        Element root = document.getDocumentElement();
        if (!"NFe".equals(localName(root)) || subtipo != TipoXml.NOTA) {
            messages.add("Business checks require a complete NFe document with the Invoice (nota) schema.");
            return report(formattedXml, true, false, messages, issues, lineLocator);
        }

        try {
            ROCDomain calculated = calculadoraService.calcularTributos(toOperation(document));
            String expectedXml = xmlService.gerarXml(calculated, TipoDocumento.NFE);
            Document expectedDocument = parse(expectedXml);
            compareTaxGroups(document, expectedDocument, issues, lineLocator);
            return report(formattedXml, true, true, messages, issues, lineLocator);
        } catch (RuntimeException | JAXBException | ParserConfigurationException | SAXException | IOException e) {
            messages.add("Business recalculation could not be completed: " + e.getMessage());
            return report(formattedXml, true, false, messages, issues, lineLocator);
        }
    }

    private XmlValidationReport report(String xml, boolean schemaValid, boolean businessChecksPerformed,
            List<String> messages, List<XmlValidationIssue> issues, LineLocator lineLocator) {
        List<XmlValidationIssue> lineIssues = new ArrayList<>(issues);
        if (!schemaValid) {
            int lineCount = xml.split("\\R", -1).length;
            boolean[] hasSchemaError = new boolean[lineCount + 1];
            for (XmlValidationIssue issue : issues) {
                if (INVALID.equals(issue.severity()) && issue.line() > 0 && issue.line() <= lineCount) {
                    hasSchemaError[issue.line()] = true;
                }
            }
            for (int line = 1; line <= lineCount; line++) {
                if (!hasSchemaError[line]) {
                    lineIssues.add(new XmlValidationIssue(line, UNVERIFIED,
                            "Not checked because the XML has schema errors."));
                }
            }
        } else if (businessChecksPerformed) {
            int lineCount = xml.split("\\R", -1).length;
            boolean[] hasIssue = new boolean[lineCount + 1];
            for (XmlValidationIssue issue : issues) {
                if (INVALID.equals(issue.severity()) && issue.line() > 0 && issue.line() <= lineCount) {
                    hasIssue[issue.line()] = true;
                }
            }
            for (int line = 1; line <= lineCount; line++) {
                if (!hasIssue[line]) {
                    lineIssues.add(new XmlValidationIssue(line, VALID, "Schema and applicable tax checks passed."));
                }
            }
        } else {
            int lineCount = xml.split("\\R", -1).length;
            boolean[] hasIssue = new boolean[lineCount + 1];
            for (XmlValidationIssue issue : issues) {
                if (issue.line() > 0 && issue.line() <= lineCount) {
                    hasIssue[issue.line()] = true;
                }
            }
            for (int line = 1; line <= lineCount; line++) {
                if (!hasIssue[line]) {
                    lineIssues.add(new XmlValidationIssue(line, UNVERIFIED,
                            "Schema passed, but business checks were not performed."));
                }
            }
        }
        return new XmlValidationReport(xml, schemaValid, businessChecksPerformed,
                List.copyOf(messages), List.copyOf(lineIssues));
    }

    private OperacaoInput toOperation(Document document) {
        Element info = firstElement(document.getDocumentElement(), "infNFe");
        Element ide = firstElement(info, "ide");
        if (ide == null) {
            throw new IllegalArgumentException("NFe has no ide element.");
        }

        String date = text(ide, "dhEmi");
        String municipality = text(ide, "cMunFG");
        if (date == null || municipality == null) {
            throw new IllegalArgumentException("NFe must provide ide/dhEmi and ide/cMunFG for recalculation.");
        }

        OperacaoInput operation = new OperacaoInput();
        operation.setId("xml-validation");
        operation.setVersao("1.0");
        operation.setDhFatoGerador(OffsetDateTime.parse(date));
        operation.setMunicipio(Long.parseLong(municipality));
        operation.setTpDoc(55);
        Element government = firstElement(ide, "gCompraGov");
        if (government != null) {
            CompraGovernamentalInput input = new CompraGovernamentalInput();
            input.setTpEnteGov(TipoEnteGovernamental.fromCodigo(integer(government, "tpEnteGov")));
            String operationType = text(government, "tpOperGov");
            if (operationType != null) {
                input.setTpOperGov(TipoOperacaoGovernamental.fromCodigo(Integer.valueOf(operationType)));
            }
            operation.setGCompraGov(input);
        }

        List<ItemOperacaoInput> items = new ArrayList<>();
        for (Element detail : childElements(info, "det")) {
            Element product = firstElement(detail, "prod");
            Element taxes = firstElement(detail, "imposto");
            Element ibsCbs = firstElement(taxes, "IBSCBS");
            if (product == null || taxes == null || ibsCbs == null) {
                throw new IllegalArgumentException(
                        "Each NFe item needs prod, imposto, and IBSCBS data to recalculate its taxes.");
            }

            ItemOperacaoInput item = new ItemOperacaoInput();
            item.setNumero(parseInteger(detail.getAttribute("nItem"), items.size() + 1));
            item.setNcm(text(product, "NCM"));
            item.setCst(text(ibsCbs, "CST"));
            item.setCClassTrib(text(ibsCbs, "cClassTrib"));
            String quantity = text(product, "qTrib");
            if (quantity == null) {
                quantity = text(product, "qCom");
            }
            if (quantity != null) {
                item.setQuantidade(new BigDecimal(quantity));
            }
            String unit = text(product, "uTrib");
            if (unit == null) {
                unit = text(product, "uCom");
            }
            item.setUnidade(unit);
            item.setGComponentesBC(components(product, taxes));
            Element selectiveTax = firstElement(taxes, "IS");
            if (selectiveTax != null) {
                ImpostoSeletivoInput selectiveInput = new ImpostoSeletivoInput();
                selectiveInput.setCst(text(selectiveTax, "CSTIS"));
                selectiveInput.setCClassTrib(text(selectiveTax, "cClassTribIS"));
                selectiveInput.setBaseCalculo(decimal(selectiveTax, "vBCIS"));
                selectiveInput.setImpostoInformado(decimal(selectiveTax, "vIS"));
                String taxQuantity = text(selectiveTax, "qTrib");
                if (taxQuantity != null) {
                    selectiveInput.setQuantidade(new BigDecimal(taxQuantity));
                }
                selectiveInput.setUnidade(text(selectiveTax, "uTrib"));
                item.setImpostoSeletivo(selectiveInput);
            }
            items.add(item);
        }
        if (items.isEmpty()) {
            throw new IllegalArgumentException("NFe has no det items to recalculate.");
        }
        operation.setItens(items);
        return operation;
    }

    private ComponentesBaseCalculoInput components(Element product, Element taxes) {
        ComponentesBaseCalculoInput components = new ComponentesBaseCalculoInput();
        components.setVProd(decimal(product, "vProd"));
        components.setVFrete(decimal(product, "vFrete"));
        components.setVSeg(decimal(product, "vSeg"));
        components.setVOutro(decimal(product, "vOutro"));
        components.setVII(decimal(product, "vII"));
        components.setVDesc(decimal(product, "vDesc"));
        components.setVPIS(descendantDecimal(taxes, "vPIS"));
        components.setVCOFINS(descendantDecimal(taxes, "vCOFINS"));
        components.setVICMS(descendantDecimal(taxes, "vICMS"));
        components.setVICMSUFDest(descendantDecimal(taxes, "vICMSUFDest"));
        components.setVFCP(descendantDecimal(taxes, "vFCP"));
        components.setVFCPUFDest(descendantDecimal(taxes, "vFCPUFDest"));
        components.setVICMSMono(descendantDecimal(taxes, "vICMSMono"));
        components.setVISSQN(descendantDecimal(taxes, "vISSQN"));
        return components;
    }

    private void compareTaxGroups(Document actualDocument, Document expectedDocument,
            List<XmlValidationIssue> issues, LineLocator locator) {
        Element actualInfo = firstElement(actualDocument.getDocumentElement(), "infNFe");
        Element expectedInfo = "infNFe".equals(localName(expectedDocument.getDocumentElement()))
                ? expectedDocument.getDocumentElement() : firstElement(expectedDocument.getDocumentElement(), "infNFe");
        if (actualInfo == null || expectedInfo == null) {
            throw new IllegalArgumentException("Could not locate NFe tax groups for comparison.");
        }

        Map<String, Element> actualDetails = new HashMap<>();
        for (Element detail : childElements(actualInfo, "det")) {
            actualDetails.put(detail.getAttribute("nItem"), detail);
        }
        for (Element expectedDetail : childElements(expectedInfo, "det")) {
            String number = expectedDetail.getAttribute("nItem");
            Element actualDetail = actualDetails.get(number);
            Element expectedTaxes = firstElement(expectedDetail, "imposto");
            if (actualDetail == null) {
                addIssue(issues, locator, actualInfo,
                        "Calculated result references item " + number + ", which is missing from the uploaded XML.");
                continue;
            }
            Element actualTaxes = firstElement(actualDetail, "imposto");
            if (actualTaxes == null) {
                addIssue(issues, locator, actualDetail, "Missing imposto group for item " + number + ".");
                continue;
            }
            compareExpectedLeaves(expectedTaxes, actualTaxes,
                    "NFe/infNFe/det[@nItem='" + number + "']/imposto", issues, locator);
        }

        Element expectedTotal = firstElement(expectedInfo, "total");
        Element actualTotal = firstElement(actualInfo, "total");
        if (expectedTotal != null) {
            if (actualTotal == null) {
                addIssue(issues, locator, actualInfo, "Missing NFe total group; calculated tax totals are expected.");
            } else {
                for (String section : List.of("ISTot", "IBSCBSTot")) {
                    Element expectedSection = firstElement(expectedTotal, section);
                    if (expectedSection == null) {
                        continue;
                    }
                    Element actualSection = firstElement(actualTotal, section);
                    if (actualSection == null) {
                        addIssue(issues, locator, actualTotal,
                                "Missing total/" + section + " group; calculated values are expected.");
                    } else {
                        compareExpectedLeaves(expectedSection, actualSection,
                                "NFe/infNFe/total/" + section, issues, locator);
                    }
                }
            }
        }
    }

    private void compareExpectedLeaves(Element expected, Element actual, String path,
            List<XmlValidationIssue> issues, LineLocator locator) {
        for (Element expectedChild : childElements(expected, null)) {
            String childPath = path + "/" + localName(expectedChild);
            List<Element> matching = childElements(actual, localName(expectedChild));
            if (matching.isEmpty()) {
                String expectedValue = childElements(expectedChild, null).isEmpty()
                        ? "; calculated value is " + expectedChild.getTextContent().trim() + "."
                        : "; calculated values are present in the calculator result.";
                addIssue(issues, locator, actual, "Missing " + childPath + expectedValue);
            } else if (childElements(expectedChild, null).isEmpty()) {
                String expectedValue = expectedChild.getTextContent().trim();
                for (Element actualChild : matching) {
                    String actualValue = actualChild.getTextContent().trim();
                    if (!sameValue(expectedValue, actualValue)) {
                        addIssue(issues, locator, actualChild,
                                childPath + " is " + actualValue + "; calculated value is " + expectedValue + ".");
                    }
                }
            } else {
                for (Element actualChild : matching) {
                    compareExpectedLeaves(expectedChild, actualChild, childPath, issues, locator);
                }
            }
        }
    }

    private void addIssue(List<XmlValidationIssue> issues, LineLocator locator, Element element, String message) {
        issues.add(new XmlValidationIssue(locator.lineFor(element), INVALID, message));
    }

    private boolean sameValue(String expected, String actual) {
        try {
            return new BigDecimal(expected).compareTo(new BigDecimal(actual)) == 0;
        } catch (NumberFormatException e) {
            return Objects.equals(expected, actual);
        }
    }

    private Document parse(String xml)
            throws ParserConfigurationException, SAXException, IOException {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        factory.setFeature(FEATURE_SECURE_PROCESSING, true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setAttribute(ACCESS_EXTERNAL_DTD, "");
        factory.setAttribute(ACCESS_EXTERNAL_SCHEMA, "");
        var builder = factory.newDocumentBuilder();
        builder.setEntityResolver((publicId, systemId) -> new InputSource(new StringReader("")));
        return builder.parse(new InputSource(new StringReader(xml)));
    }

    private String format(Document document) throws TransformerException {
        TransformerFactory factory = TransformerFactory.newInstance();
        factory.setFeature(FEATURE_SECURE_PROCESSING, true);
        factory.setAttribute(ACCESS_EXTERNAL_DTD, "");
        factory.setAttribute(ACCESS_EXTERNAL_STYLESHEET, "");
        var transformer = factory.newTransformer();
        transformer.setOutputProperty(OutputKeys.INDENT, "yes");
        transformer.setOutputProperty(OutputKeys.ENCODING, "UTF-8");
        transformer.setOutputProperty("{http://xml.apache.org/xslt}indent-amount", "2");
        StringWriter writer = new StringWriter();
        transformer.transform(new DOMSource(document), new StreamResult(writer));
        return writer.toString();
    }

    private LineLocator locateLines(String xml)
            throws ParserConfigurationException, SAXException, IOException {
        var factory = javax.xml.parsers.SAXParserFactory.newInstance();
        factory.setNamespaceAware(true);
        factory.setFeature(FEATURE_SECURE_PROCESSING, true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        var reader = factory.newSAXParser().getXMLReader();
        LineLocator locator = new LineLocator();
        reader.setContentHandler(locator);
        reader.setEntityResolver((publicId, systemId) -> new InputSource(new StringReader("")));
        reader.parse(new InputSource(new StringReader(xml)));
        return locator;
    }

    private int parseLine(Exception exception) {
        if (exception instanceof SAXParseException saxException && saxException.getLineNumber() > 0) {
            return saxException.getLineNumber();
        }
        return 1;
    }

    private BigDecimal decimal(Element element, String name) {
        String value = text(element, name);
        return value == null ? null : new BigDecimal(value);
    }

    private BigDecimal descendantDecimal(Element element, String name) {
        String value = descendantText(element, name);
        return value == null ? null : new BigDecimal(value);
    }

    private Integer integer(Element element, String name) {
        String value = text(element, name);
        return value == null ? null : Integer.valueOf(value);
    }

    private Integer parseInteger(String value, int fallback) {
        return value == null || value.isBlank() ? fallback : Integer.valueOf(value);
    }

    private String text(Element element, String name) {
        Element child = firstElement(element, name);
        return child == null ? null : child.getTextContent().trim();
    }

    private String descendantText(Element element, String name) {
        Element child = firstDescendant(element, name);
        return child == null ? null : child.getTextContent().trim();
    }

    private Element firstElement(Element element, String name) {
        if (element == null) {
            return null;
        }
        for (Element child : childElements(element, null)) {
            if (name.equals(localName(child))) {
                return child;
            }
        }
        return null;
    }

    private Element firstDescendant(Element element, String name) {
        if (element == null) {
            return null;
        }
        var nodes = element.getElementsByTagNameNS("*", name);
        return nodes.getLength() == 0 ? null : (Element) nodes.item(0);
    }

    private List<Element> childElements(Element element, String name) {
        List<Element> children = new ArrayList<>();
        for (Node node = element.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node instanceof Element child && (name == null || name.equals(localName(child)))) {
                children.add(child);
            }
        }
        return children;
    }

    private String localName(Element element) {
        return element.getLocalName() == null ? element.getTagName() : element.getLocalName();
    }

    private String elementPath(Element element) {
        Deque<String> parts = new ArrayDeque<>();
        for (Node node = element; node instanceof Element current; node = node.getParentNode()) {
            int index = 1;
            for (Node sibling = current.getPreviousSibling(); sibling != null; sibling = sibling.getPreviousSibling()) {
                if (sibling instanceof Element siblingElement
                        && localName(current).equals(localName(siblingElement))) {
                    index++;
                }
            }
            parts.addFirst("/" + localName(current) + "[" + index + "]");
        }
        return String.join("", parts);
    }

    private final class LineLocator extends DefaultHandler {
        private final Map<String, Integer> linesByPath = new HashMap<>();
        private final Deque<Frame> frames = new ArrayDeque<>();
        private org.xml.sax.Locator locator;

        @Override
        public void setDocumentLocator(org.xml.sax.Locator locator) {
            this.locator = locator;
        }

        @Override
        public void startElement(String uri, String local, String qName, Attributes attributes) {
            String name = local == null || local.isEmpty() ? stripPrefix(qName) : local;
            Frame parent = frames.peek();
            int index = parent == null ? 1 : parent.childCounts.merge(name, 1, Integer::sum);
            String path = (parent == null ? "" : parent.path) + "/" + name + "[" + index + "]";
            linesByPath.put(path, locator == null ? 1 : locator.getLineNumber());
            frames.push(new Frame(path));
        }

        @Override
        public void endElement(String uri, String local, String qName) {
            frames.pop();
        }

        private int lineFor(Element element) {
            return linesByPath.getOrDefault(elementPath(element), 1);
        }

        private String stripPrefix(String name) {
            int colon = name.indexOf(':');
            return colon < 0 ? name : name.substring(colon + 1);
        }
    }

    private static final class Frame {
        private final String path;
        private final Map<String, Integer> childCounts = new HashMap<>();

        private Frame(String path) {
            this.path = path;
        }
    }
}
