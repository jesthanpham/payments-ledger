package dev.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verify;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.support.CronExpression;

/** How the daily job is switched on and scheduled, and what it does with a file that is too big. No database needed. */
class ReconciliationJobWiringTest {

    @TempDir
    Path directory;

    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private final Logger jobLogger = (Logger) LoggerFactory.getLogger(ReconciliationJob.class);

    @BeforeEach
    void captureLogs() {
        logs.start();
        jobLogger.addAppender(logs);
    }

    @AfterEach
    void releaseLogs() {
        jobLogger.detachAppender(logs);
    }

    private ApplicationContextRunner runner() {
        return new ApplicationContextRunner()
                .withUserConfiguration(ReconciliationJob.class)
                .withBean(ReconciliationService.class, () -> mock(ReconciliationService.class))
                .withBean(Clock.class, () -> Clock.fixed(Instant.parse("2018-05-11T12:00:00Z"), ZoneOffset.UTC));
    }

    @Test
    void theJobDoesNotExistUnlessTheDirectoryPropertyIsSet() {
        runner().run(context -> assertThat(context).doesNotHaveBean(ReconciliationJob.class));
    }

    @Test
    void theJobExistsWhenLedgerReconciliationDirectoryIsSet() {
        runner().withPropertyValues("ledger.reconciliation.directory=" + directory)
                .run(context -> assertThat(context).hasSingleBean(ReconciliationJob.class));
    }

    @Test
    void otherSimilarPropertiesDoNotSwitchTheJobOn() {
        runner().withPropertyValues("ledger.reconciliation.dir=" + directory, "ledger.reconcile.directory=" + directory)
                .run(context -> assertThat(context).doesNotHaveBean(ReconciliationJob.class));
    }

    @Test
    void theScheduleIsSixInTheMorningUtcEveryDay() throws NoSuchMethodException {
        Scheduled scheduled = ReconciliationJob.class.getMethod("reconcileYesterday").getAnnotation(Scheduled.class);

        assertThat(scheduled).isNotNull();
        assertThat(scheduled.zone()).isEqualTo("UTC");
        CronExpression cron = CronExpression.parse(scheduled.cron());
        ZonedDateTime before = ZonedDateTime.of(2026, 1, 31, 5, 59, 0, 0, ZoneOffset.UTC);
        ZonedDateTime first = cron.next(before);
        assertThat(first).isEqualTo(ZonedDateTime.of(2026, 1, 31, 6, 0, 0, 0, ZoneOffset.UTC));
        assertThat(cron.next(first)).isEqualTo(ZonedDateTime.of(2026, 2, 1, 6, 0, 0, 0, ZoneOffset.UTC));
    }

    @Test
    void aFileOverTheUploadLimitIsSkippedWithAWarningAndNeverRead() throws IOException {
        ReconciliationService service = mock(ReconciliationService.class);
        Path file = directory.resolve("2018-05-10.csv");
        sparseFile(file, ReconciliationController.MAX_FILE_BYTES + 1L);

        new ReconciliationJob(directory, service, jobClock()).reconcileYesterday();

        verifyNoInteractions(service);
        assertThat(logs.list).filteredOn(e -> e.getLevel() == Level.WARN).singleElement()
                .extracting(ILoggingEvent::getFormattedMessage).asString()
                .contains("2018-05-10").contains("larger than " + ReconciliationController.MAX_FILE_BYTES);
        assertThat(logs.list).filteredOn(e -> e.getLevel() == Level.ERROR).isEmpty();
    }

    @Test
    void aFileExactlyAtTheLimitIsStillProcessed() throws IOException {
        ReconciliationService service = mock(ReconciliationService.class);
        sparseFile(directory.resolve("2018-05-10.csv"), ReconciliationController.MAX_FILE_BYTES);

        new ReconciliationJob(directory, service, jobClock()).reconcileYesterday();

        verify(service).reconcile(eq(LocalDate.of(2018, 5, 10)), any());
    }

    private static Clock jobClock() {
        return Clock.fixed(Instant.parse("2018-05-11T06:00:00Z"), ZoneOffset.UTC);
    }

    private static void sparseFile(Path file, long size) throws IOException {
        try (RandomAccessFile f = new RandomAccessFile(file.toFile(), "rw")) {
            f.setLength(size);
        }
        assertThat(Files.size(file)).isEqualTo(size);
    }
}
