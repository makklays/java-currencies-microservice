package com.techmatrix18.client;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;
import reactor.core.publisher.Mono;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.StringReader;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Currency;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * ECB (European Central Bank) Client for interacting with the ECB API.
 *
 * @author Alexander Kuziv <makklays@gmail.com>
 * @company TechMatrix18
 * @version 0.0.1
 * @since 05.12.2026
 */

@Component
public class EcbClient {

    private static final Logger log = LoggerFactory.getLogger(EcbClient.class);
    private static final String ECB_DAILY_XML_URL = "https://www.ecb.europa.eu/stats/eurofxref/eurofxref-daily.xml";

    private final WebClient webClient;

    public EcbClient(WebClient.Builder webClientBuilder) {
        this.webClient = webClientBuilder.build();
    }

    public record EcbFeedResult(String exchangeDate, Map<String, EcbCurrencyItem> rates) {}

    public record EcbCurrencyItem(String code, int numericCode, String title, BigDecimal rate) {}

    /**
     * Загружает и парсит актуальные курсы валют к EUR с официального XML-фида ЕЦБ.
     */
    public Mono<EcbFeedResult> fetchDailyRates() {
        return webClient.get()
                .uri(ECB_DAILY_XML_URL)
                .retrieve()
                .bodyToMono(String.class)
                .map(this::parseEcbXml)
                .doOnSuccess(res -> log.info("ECB: Загружено {} валют на дату {}", res.rates().size(), res.exchangeDate()))
                .doOnError(err -> log.error("ECB: Ошибка при получении курсов от ЕЦБ: {}", err.getMessage()));
    }

    /**
     * Парсит XML-фид ЕЦБ и возвращает объект с курсами валют.
     *
     * @param xml XML-строка с данными от ЕЦБ
     * @return EcbFeedResult с курсами валют
     */
    private EcbFeedResult parseEcbXml(String xml) {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature("http://apache.org", true); // защита от XXE
            Document doc = factory.newDocumentBuilder().parse(new InputSource(new StringReader(xml)));

            String exchangeDate = LocalDate.now().toString();
            Map<String, EcbCurrencyItem> rates = new LinkedHashMap<>();

            // Базовая валюта ЕЦБ — всегда EUR = 1.0000
            rates.put("EUR", new EcbCurrencyItem("EUR", 978, "Euro", BigDecimal.ONE));

            NodeList cubes = doc.getElementsByTagName("Cube");
            for (int i = 0; i < cubes.getLength(); i++) {
                Element el = (Element) cubes.item(i);

                if (el.hasAttribute("time")) {
                    exchangeDate = el.getAttribute("time");
                }

                if (el.hasAttribute("currency") && el.hasAttribute("rate")) {
                    String code = el.getAttribute("currency").toUpperCase();
                    BigDecimal rate = new BigDecimal(el.getAttribute("rate"));

                    int numericCode = 0;
                    String title = code;
                    try {
                        Currency javaCurrency = Currency.getInstance(code);
                        numericCode = javaCurrency.getNumericCode();
                        title = javaCurrency.getDisplayName(Locale.ENGLISH);
                    } catch (IllegalArgumentException ignored) {
                        // На случай редких кодов, отсутствующих в стандартном справочнике JVM
                    }

                    rates.put(code, new EcbCurrencyItem(code, numericCode, title, rate));
                }
            }

            return new EcbFeedResult(exchangeDate, rates);
        } catch (Exception e) {
            throw new RuntimeException("Failed to parse ECB XML feed", e);
        }
    }
}

