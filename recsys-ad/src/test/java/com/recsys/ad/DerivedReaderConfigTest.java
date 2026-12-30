package com.recsys.ad;

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 派生读库单独选账号，主库、广告库以及未切换的宿主保持原有配置。 */
class DerivedReaderConfigTest {
    @TempDir Path directory;

    private final MockEnvironment env = new MockEnvironment().withProperty("PG_DB", "catalog")
            .withProperty("PG_USER", "application").withProperty("PG_PASSWORD", "original");

    @Test void unchangedWhenNotSelected() {
        try (var ds = (HikariDataSource) new AdShardingConfig(env).derivedDbDataSource()) {
            assertThat(ds.getUsername()).isEqualTo("application");
            assertThat(ds.getPassword()).isEqualTo("original");
            assertThat(ds.getJdbcUrl()).contains("/catalog?");
            assertThat(ds.isReadOnly()).isFalse();
        }
    }

    @Test void readerDoesNotChangeAdCredentials() throws IOException {
        var file = Files.writeString(directory.resolve("secret"), "read-me \r\n");
        env.withProperty("DERIVED_PG_DB", "snapshot").withProperty("DERIVED_PG_USER", "reader")
                .withProperty("DERIVED_PG_PASSWORD_FILE", file.toString());
        var config = new AdShardingConfig(env);
        try (var reader = (HikariDataSource) config.derivedDbDataSource();
             var ad = (HikariDataSource) config.adDbDataSource()) {
            assertThat(reader.getJdbcUrl()).contains("/snapshot?");
            assertThat(reader.getUsername()).isEqualTo("reader");
            assertThat(reader.getPassword()).isEqualTo("read-me ");
            assertThat(reader.isReadOnly()).isTrue();
            assertThat(ad.getUsername()).isEqualTo("application");
            assertThat(ad.getPassword()).isEqualTo("original");
            assertThat(ad.isReadOnly()).isFalse();
        }
    }

    @Test void incompleteCredentialsNeverUsePrimary() throws IOException {
        var file = directory.resolve("secret");
        var config = new AdShardingConfig(env);
        env.withProperty("DERIVED_PG_PASSWORD_FILE", file.toString());
        assertThatThrownBy(config::derivedDbDataSource).isInstanceOf(IllegalStateException.class);
        env.withProperty("DERIVED_PG_USER", "reader");
        assertThatThrownBy(config::derivedDbDataSource).isInstanceOf(IllegalStateException.class);
        env.withProperty("DERIVED_PG_DB", "snapshot");
        assertThatThrownBy(config::derivedDbDataSource).isInstanceOf(IllegalStateException.class);
        for (String value : new String[]{"", " ", "one\ntwo", "x".repeat(4097)}) {
            Files.writeString(file, value);
            assertThatThrownBy(config::derivedDbDataSource).isInstanceOf(IllegalStateException.class);
        }
        Files.writeString(file, "valid");
        env.setProperty("DERIVED_PG_PASSWORD_FILE", "");
        assertThatThrownBy(config::derivedDbDataSource).isInstanceOf(IllegalStateException.class);
    }
}
