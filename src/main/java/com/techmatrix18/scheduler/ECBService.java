package com.techmatrix18.scheduler;

import com.techmatrix18.model.Currency;
import com.techmatrix18.model.CurrencyCqrsRead;
import com.techmatrix18.repository.CurrencyCqrsReadRepository;
import com.techmatrix18.repository.CurrencyRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.StringReader;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Service class for fetching and updating exchange rates from the European Central Bank (ECB).
 *
 * @author Alexander Kuziv <makklays@gmail.com>
 * @company TechMatrix18
 * @version 0.0.1
 * @since 05.12.2026
 */

@Service
public class ECBService {

    private static final Logger log = LoggerFactory.getLogger(ECBService.class);
    private static final BigDecimal BANK_SPREAD = new BigDecimal("1.005"); // +0.5% коммерческий спред на продажу

    private final WebClient webClient;
    private final CurrencyRepository currencyRepository;
    private final CurrencyCqrsReadRepository cqrsReadRepository;

    public ECBService(WebClient.Builder webClientBuilder,
                      CurrencyRepository currencyRepository,
                      CurrencyCqrsReadRepository cqrsReadRepository) {
        this.webClient = webClientBuilder
                .baseUrl("https://www.ecb.europa.eu/stats/eurofxref/eurofxref-daily.xml")
                .build();
        this.currencyRepository = currencyRepository;
        this.cqrsReadRepository = cqrsReadRepository;
    }

    /**
     * Запускается каждый час (и можно вызывать вручную из контроллера).
     */
    @Scheduled(cron = "0 0 * * * *") // каждый час
    public void fetchCurrencyRates() {
        syncRates().subscribe(
                count -> log.info("ECB: Успешно синхронизировано {} валют в БД", count),
                error -> log.error("ECB: Ошибка при обновлении курсов: {}", error.getMessage())
        );
    }

    /**
     * Реактивный метод загрузки, парсинга и сохранения курсов ЕЦБ в Write и Read таблицы.
     */
    public Mono<Long> syncRates() {
        return webClient.get()
                .retrieve()
                .bodyToMono(String.class)
                .flatMapMany(xml -> Flux.fromIterable(parseEcbXml(xml)))
                .flatMap(this::saveOrUpdateCurrency)
                .count();
    }

    /**
     * Сохраняет или обновляет курс валюты в основной таблице и синхронизирует с CQRS Read-таблицей.
     *
     * @param item объект с данными о валюте
     * @return Mono<Currency> с сохранённой или обновлённой сущностью
     */
    private Mono<Currency> saveOrUpdateCurrency(EcbRateItem item) {
        double buyPrice = item.rate().setScale(4, RoundingMode.HALF_UP).doubleValue();
        double sellPrice = item.rate().multiply(BANK_SPREAD).setScale(4, RoundingMode.HALF_UP).doubleValue();

        // 1. Сохраняем в основную таблицу currencies (Write)
        Mono<Currency> writeMono = currencyRepository.findByCc(item.code())
                .defaultIfEmpty(new Currency())
                .flatMap(entity -> {
                    entity.setCc(item.code());
                    entity.setR030(item.numericCode());
                    entity.setTitle(item.title());
                    entity.setBuyPrice(buyPrice);
                    entity.setSellPrice(sellPrice);
                    entity.setExchangedate(item.exchangeDate());
                    if (entity.getCreatedAt() == null) {
                        entity.setCreatedAt(LocalDateTime.now());
                    }
                    return currencyRepository.save(entity);
                });

        // 2. Синхронизируем CQRS Read-таблицу currencies_cqrs_read
        Mono<CurrencyCqrsRead> readMono = cqrsReadRepository.findByCc(item.code())
                .defaultIfEmpty(new CurrencyCqrsRead())
                .flatMap(readEntity -> {
                    readEntity.setCc(item.code());
                    readEntity.setR030(item.numericCode());
                    readEntity.setTitle(item.title());
                    readEntity.setBuyPrice(buyPrice);
                    readEntity.setSellPrice(sellPrice);
                    readEntity.setExchangedate(item.exchangeDate());
                    readEntity.setUpdatedAt(LocalDateTime.now());
                    return cqrsReadRepository.save(readEntity);
                });

        return Mono.zip(writeMono, readMono).map(tuple -> tuple.getT1());
    }

    /**
     * Парсит XML-фид ЕЦБ и возвращает список объектов EcbRateItem.
     *
     * @param xml XML-строка с курсами валют
     * @return список EcbRateItem
     */
    private List<EcbRateItem> parseEcbXml(String xml) {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            Document doc = factory.newDocumentBuilder().parse(new InputSource(new StringReader(xml)));

            String exchangeDate = LocalDate.now().toString();
            List<EcbRateItem> result = new ArrayList<>();

            // Базовая валюта ЕЦБ — всегда EUR
            result.add(new EcbRateItem("EUR", 978, "Euro", BigDecimal.ONE, exchangeDate));

            NodeList cubes = doc.getElementsByTagName("Cube");
            for (int i = 0; i < cubes.getLength(); i++) {
                Element el = (Element) cubes.item(i);

                if (el.hasAttribute("time")) {
                    exchangeDate = el.getAttribute("time");
                    // Обновляем дату у базового EUR
                    result.set(0, new EcbRateItem("EUR", 978, "Euro", BigDecimal.ONE, exchangeDate));
                }

                if (el.hasAttribute("currency") && el.hasAttribute("rate")) {
                    String code = el.getAttribute("currency").toUpperCase();
                    BigDecimal rate = new BigDecimal(el.getAttribute("rate"));

                    int numericCode = 0;
                    String title = code;
                    try {
                        java.util.Currency jvmCurrency = java.util.Currency.getInstance(code);
                        numericCode = jvmCurrency.getNumericCode();
                        title = jvmCurrency.getDisplayName(Locale.ENGLISH);
                    } catch (IllegalArgumentException ignored) {
                    }

                    result.add(new EcbRateItem(code, numericCode, title, rate, exchangeDate));
                }
            }
            return result;
        } catch (Exception e) {
            throw new RuntimeException("Failed to parse ECB XML feed", e);
        }
    }

    /**
     * Внутренний record для хранения данных о валюте из XML-фида ЕЦБ.
     */
    private record EcbRateItem(String code, int numericCode, String title, BigDecimal rate, String exchangeDate) {}
}

