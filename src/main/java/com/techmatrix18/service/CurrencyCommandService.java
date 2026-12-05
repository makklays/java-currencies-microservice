package com.techmatrix18.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.techmatrix18.client.EcbClient;
import com.techmatrix18.model.CurrenciesIdempotency;
import com.techmatrix18.model.Currency;
import com.techmatrix18.model.CurrencyCqrsRead;
import com.techmatrix18.model.OutboxEvent;
import com.techmatrix18.repository.CurrencyCqrsReadRepository;
import com.techmatrix18.repository.CurrencyRepository;
import com.techmatrix18.repository.CurrenciesIdempotencyRepository;
import com.techmatrix18.repository.OutboxEventRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import io.r2dbc.postgresql.codec.Json;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * CurrencyCommandService - Сервис для обработки команд на обновление курсов валют с поддержкой идемпотентности и паттерна Outbox.
 *
 * @author Alexander Kuziv <makklays@gmail.com>
 * @company TechMatrix18
 * @version 0.0.1
 * @since 05.12.2026
 */

@Service
public class CurrencyCommandService {

    private static final Logger log = LoggerFactory.getLogger(CurrencyCommandService.class);

    private final CurrencyRepository currencyRepo;
    private final CurrenciesIdempotencyRepository idempotencyRepo;
    private final OutboxEventRepository outboxRepo;
    private final ObjectMapper objectMapper;

    public CurrencyCommandService(CurrencyRepository currencyRepo,
                                  CurrenciesIdempotencyRepository idempotencyRepo,
                                  OutboxEventRepository outboxRepo,
                                  ObjectMapper objectMapper) {
        this.currencyRepo = currencyRepo;
        this.idempotencyRepo = idempotencyRepo;
        this.outboxRepo = outboxRepo;
        this.objectMapper = objectMapper;
    }

    /**
     * Обновление курса с Идемпотентностью и Outbox Pattern
     */
    @Transactional
    public Mono<Void> updateCurrencyRate(String correlationId, String code, Double buyPrice, Double sellPrice, String updatedAt) {
        log.info("[Correlation-ID: {}] Сервис записи: Старт транзакции.", correlationId);

        // 1. ПРОВЕРКА ИДЕМПОТЕНТНОСТИ
        return idempotencyRepo.findById(correlationId)
            .flatMap(idempotencyRecord -> {
                // Если ключ найден — это дубликат. Возвращаем пустой Mono (Идемпотентный успех)
                log.warn("[Correlation-ID: {}] Идемпотентность: Запрос уже обрабатывался со статусом {}. Пропускаем дубликат.",
                    correlationId, idempotencyRecord.getStatus());
                return Mono.empty();
            })
            // Если ключа нет — flatMap вернет empty, и сработает switchIfEmpty (основная транзакция)
            .switchIfEmpty(Mono.defer(() -> {

                // 2. РЕГИСТРИРУЕМ КЛЮЧ ИДЕМПОТЕНТНОСТИ (Статус PROCESSING)
                CurrenciesIdempotency idempotency = new CurrenciesIdempotency();
                idempotency.setIdempotencyKey(correlationId);
                idempotency.setStatus("PROCESSING");
                idempotency.setCreatedAt(LocalDateTime.now());

                return idempotencyRepo.save(idempotency)
                    // 3. ОБНОВЛЯЕМ ВАЛЮТУ В ОСНОВНОЙ ТАБЛИЦЕ
                    .then(currencyRepo.findByCc(code))
                    .flatMap(currencyEntity -> {
                        currencyEntity.setBuyPrice(buyPrice);
                        currencyEntity.setSellPrice(sellPrice);
                        if (updatedAt != null) {
                            currencyEntity.setExchangedate(updatedAt);
                        }
                        return currencyRepo.save(currencyEntity);
                    })
                    // 4. ЗАПИСЫВАЕМ СОБЫТИЕ В ТАБЛИЦУ OUTBOX (В той же транзакции!)
                    .flatMap(savedCurrency -> {
                        return Mono.fromCallable(() -> {
                                OutboxEvent outbox = new OutboxEvent();
                                outbox.setId(UUID.randomUUID());
                                outbox.setAggregateType("Currency");
                                outbox.setAggregateId(savedCurrency.getId().toString());
                                outbox.setEventType("CurrencyUpdated");
                                outbox.setProcessed(false);
                                outbox.setCreatedAt(LocalDateTime.now());

                                // Сериализуем сущность Currency в JSONB payload
                                String jsonPayload = objectMapper.writeValueAsString(savedCurrency);
                                outbox.setPayload(Json.of(jsonPayload));

                                return outbox;
                            })
                            .flatMap(outboxRepo::save);
                    })
                    // 5. ПЕРЕВОДИМ ИДЕМПОТЕНТНОСТЬ В СТАТУС COMPLETED
                    .flatMap(savedOutbox -> idempotencyRepo.findById(correlationId))
                    .flatMap(completedIdempotency -> {
                        completedIdempotency.setStatus("COMPLETED");
                        completedIdempotency.setResponseBody("{\"status\":\"SUCCESS\"}");
                        completedIdempotency.setNewEntry(false); // <-- добавляю эту строчку, чтобы R2DBC сделал UPDATE!
                        return idempotencyRepo.save(completedIdempotency);
                    })
                    .doOnSuccess(v -> log.info("[Correlation-ID: {}] Сервис записи: Курс сохранен, Outbox записан, транзакция успешно завершена.", correlationId))
                    .then();
            }))
            .then();
    }

    /**
     * Загружает курсы валют от Европейского центрального банка (ЕЦБ)
     * и синхронизирует обе таблицы CQRS (currencies и currencies_cqrs_read).
     */
    public Mono<Integer> syncRatesFromEcb(EcbClient ecbRateClient,
                                          CurrencyCqrsReadRepository cqrsReadRepo) {
        return ecbRateClient.fetchDailyRates()
                .flatMapMany(feed -> Flux.fromIterable(feed.rates().values())
                        .flatMap(item -> upsertCurrency(item, feed.exchangeDate(), cqrsReadRepo))
                )
                .count()
                .map(Long::intValue);
    }

    private Mono<Currency> upsertCurrency(EcbClient.EcbCurrencyItem item,
                                          String exchangeDate,
                                          CurrencyCqrsReadRepository cqrsReadRepo) {
        double rateValue = item.rate().doubleValue();

        // 1. Обновляем или создаём запись в основной таблице currencies (Write)
        Mono<Currency> writeMono = currencyRepo.findByCc(item.code())
                .defaultIfEmpty(new Currency())
                .flatMap(currency -> {
                    currency.setCc(item.code());
                    currency.setR030(item.numericCode());
                    currency.setTitle(item.title());
                    currency.setBuyPrice(rateValue);
                    currency.setSellPrice(rateValue);
                    currency.setExchangedate(exchangeDate);
                    if (currency.getCreatedAt() == null) {
                        currency.setCreatedAt(LocalDateTime.now());
                    }
                    return currencyRepo.save(currency);
                });

        // 2. Синхронизируем CQRS Read-таблицу currencies_cqrs_read
        Mono<CurrencyCqrsRead> readMono = cqrsReadRepo.findByCc(item.code())
                .defaultIfEmpty(new CurrencyCqrsRead())
                .flatMap(readEntity -> {
                    readEntity.setCc(item.code());
                    readEntity.setR030(item.numericCode());
                    readEntity.setTitle(item.title());
                    readEntity.setBuyPrice(rateValue);
                    readEntity.setSellPrice(rateValue);
                    readEntity.setExchangedate(exchangeDate);
                    readEntity.setUpdatedAt(LocalDateTime.now());
                    return cqrsReadRepo.save(readEntity);
                });

        return Mono.zip(writeMono, readMono)
                .map(tuple -> tuple.getT1());
    }
}

