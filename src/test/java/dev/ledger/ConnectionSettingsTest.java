package dev.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class ConnectionSettingsTest extends IntegrationTest {

    @Autowired
    DataSource dataSource;

    @Test
    void pooledConnectionsEndSessionsThatSitIdleInATransactionFor15Seconds() throws SQLException {
        try (var connection = dataSource.getConnection(); Statement s = connection.createStatement();
             ResultSet rs = s.executeQuery("SHOW idle_in_transaction_session_timeout")) {
            rs.next();
            assertThat(rs.getString(1)).isEqualTo("15s");
        }
    }
}
