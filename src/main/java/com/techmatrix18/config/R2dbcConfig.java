package com.techmatrix18.config;

import io.r2dbc.postgresql.codec.Json;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.convert.converter.Converter;
import org.springframework.data.convert.ReadingConverter;
import org.springframework.data.convert.WritingConverter;
import org.springframework.data.r2dbc.convert.R2dbcCustomConversions;
import org.springframework.data.r2dbc.dialect.PostgresDialect;

import java.util.List;

/**
 * Конфигурация R2DBC для поддержки конвертации JSONB в PostgreSQL.
 *
 * @author Alexander Kuziv <makklays@gmail.com>
 * @company TechMatrix18
 * @version 0.0.1
 * @since 05.12.2026
 */

@Configuration
public class R2dbcConfig {

    @Bean
    public R2dbcCustomConversions r2dbcCustomConversions() {
        return R2dbcCustomConversions.of(PostgresDialect.INSTANCE,
                List.of(new StringToJsonConverter(), new JsonToStringConverter()));
    }

    @WritingConverter
    static class StringToJsonConverter implements Converter<String, Json> {
        @Override
        public Json convert(String source) {
            return Json.of(source);
        }
    }

    @ReadingConverter
    static class JsonToStringConverter implements Converter<Json, String> {
        @Override
        public String convert(Json source) {
            return source.asString();
        }
    }
}

