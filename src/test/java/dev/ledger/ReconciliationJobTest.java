package dev.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import dev.ledger.TestcontainersConfiguration.TestClock;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;

/** The scheduled method is called directly; the cron timing itself is Spring's job. */
class ReconciliationJobTest extends IntegrationTest {

    @Autowired
    ReconciliationService service;

    @Autowired
    TestClock clock;

    @TempDir
    Path directory;

    ReconciliationJob job;
    ListAppender<ILoggingEvent> logs = new ListAppender<>();
    Logger jobLogger = (Logger) LoggerFactory.getLogger(ReconciliationJob.class);

    @BeforeEach
    void setUp() {
        clock.setNow(Instant.parse("2018-05-11T06:00:00Z")); // so "yesterday" is 2018-05-10
        job = new ReconciliationJob(directory, service, clock);
        logs.start();
        jobLogger.addAppender(logs);
    }

    @AfterEach
    void tearDown() {
        jobLogger.detachAppender(logs);
        clock.reset();
    }

    @Test
    void readsYesterdaysFileAndStoresARun() throws IOException {
        Files.writeString(directory.resolve("2018-05-10.csv"), "reference,kind,amount_minor,currency\nsome-ref,DEPOSIT,5,CAD\n");

        job.reconcileYesterday();

        var run = db.sql("SELECT id, bank_rows, matched FROM reconciliation_runs WHERE run_date = DATE '2018-05-10'")
                .query().singleRow();
        assertThat(run.get("bank_rows")).isEqualTo(1);
        assertThat(run.get("matched")).isEqualTo(0);
        assertThat(messages(Level.INFO)).singleElement().asString().contains("2018-05-10").contains("1 mismatches");
    }

    @Test
    void aMissingFileIsAWarningNotACrash() {
        job.reconcileYesterday();

        assertThat(runs("2018-05-10")).isZero();
        assertThat(messages(Level.WARN)).singleElement().asString().contains("2018-05-10").contains("does not exist");
    }

    @Test
    void aBadFileIsAWarningWithTheLineAndNoRunIsStored() throws IOException {
        Files.writeString(directory.resolve("2018-05-10.csv"), "reference,kind,amount_minor,currency\nx,DEPOSIT,-5,CAD\n");

        job.reconcileYesterday();

        assertThat(runs("2018-05-10")).isZero();
        assertThat(messages(Level.WARN)).singleElement().asString().contains("line 2");
    }

    @Test
    void anUnexpectedFailureIsLoggedAsAnErrorAndNotThrown() throws IOException {
        Files.writeString(directory.resolve("2018-05-10.csv"), "reference,kind,amount_minor,currency\n");
        ReconciliationService broken = mock(ReconciliationService.class);
        when(broken.reconcile(any(), any())).thenThrow(new IllegalStateException("database exploded"));

        new ReconciliationJob(directory, broken, clock).reconcileYesterday(); // must not throw

        assertThat(messages(Level.ERROR)).singleElement().asString().contains("2018-05-10").contains("failed unexpectedly");
    }

    private long runs(String date) {
        return db.sql("SELECT count(*) FROM reconciliation_runs WHERE run_date = ?::date").param(date).query(Long.class).single();
    }

    private List<String> messages(Level level) {
        return logs.list.stream().filter(e -> e.getLevel() == level).map(ILoggingEvent::getFormattedMessage).toList();
    }
}
