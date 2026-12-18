package dev.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;

import dev.ledger.Api.Res;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import tools.jackson.databind.JsonNode;

/** A bug on the server must become a bare 500 INTERNAL_ERROR that tells the caller nothing about the inside. */
class InternalErrorTest extends IntegrationTest {

    private static final String SECRET = "secret-internal-detail jdbc:postgresql://db.internal:5432/ledger SELECT * FROM accounts";

    @MockitoSpyBean
    LedgerService ledger;

    @Test
    void anUnexpectedExceptionIsAnOpaque500() {
        UUID id = UUID.randomUUID();
        doThrow(new IllegalStateException(SECRET)).when(ledger).getAccount(eq(id));

        Res r = api.get("/accounts/" + id);

        assertOpaque500(r);
    }

    @Test
    void aDatabaseErrorThatIsNotAnOutageIsAlsoAnOpaque500() {
        UUID id = UUID.randomUUID();
        doThrow(new DataIntegrityViolationException(SECRET, new java.sql.SQLException(SECRET, "23514")))
                .when(ledger).getTransfer(eq(id));

        Res r = api.get("/transfers/" + id);

        assertOpaque500(r);
    }

    private static void assertOpaque500(Res r) {
        assertThat(r.status()).isEqualTo(500);
        assertThat(r.code()).isEqualTo("INTERNAL_ERROR");
        assertThat(r.json().path("detail").asString()).isEqualTo("Unexpected error");
        assertThat(r.json().path("status").asInt()).isEqualTo(500);
        List<String> fields = new ArrayList<>();
        for (String name : r.json().propertyNames()) {
            fields.add(name);
        }
        assertThat(fields).as("only the standard problem fields and the code").isSubsetOf(
                "type", "title", "status", "detail", "instance", "code");
        for (String leak : new String[] {"secret", "jdbc", "SELECT", "Exception", "dev.ledger", "\tat ", "trace", "constraint"}) {
            assertThat(r.raw()).as("the body must not contain '%s'", leak).doesNotContain(leak);
        }
        JsonNode body = r.json();
        assertThat(body.path("title").asString()).isEqualTo("Internal Server Error");
    }
}
