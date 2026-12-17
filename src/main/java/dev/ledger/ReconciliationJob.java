package dev.ledger;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Every day at 06:00 UTC, reconciles yesterday using the file "yyyy-MM-dd.csv" from the configured directory.
 * It only exists when ledger.reconciliation.directory is set. A missing or bad file is logged, never thrown,
 * so a bad day cannot stop the application or the next day's run.
 */
@Component
@EnableScheduling
@ConditionalOnProperty("ledger.reconciliation.directory")
public class ReconciliationJob {

    private static final Logger log = LoggerFactory.getLogger(ReconciliationJob.class);

    private final Path directory;
    private final ReconciliationService service;
    private final Clock clock;

    public ReconciliationJob(@Value("${ledger.reconciliation.directory}") Path directory,
                             ReconciliationService service, Clock clock) {
        this.directory = directory;
        this.service = service;
        this.clock = clock;
    }

    @Scheduled(cron = "0 0 6 * * *", zone = "UTC")
    public void reconcileYesterday() {
        LocalDate yesterday = clock.instant().atZone(ZoneOffset.UTC).toLocalDate().minusDays(1);
        Path file = directory.resolve(yesterday + ".csv");
        try {
            if (!Files.isRegularFile(file)) {
                log.warn("Reconciliation for {} skipped: bank file {} does not exist", yesterday, file);
                return;
            }
            if (Files.size(file) > ReconciliationController.MAX_FILE_BYTES) {
                log.warn("Reconciliation for {} skipped: bank file {} is larger than {} bytes", yesterday, file,
                        ReconciliationController.MAX_FILE_BYTES);
                return;
            }
            var run = service.reconcile(yesterday, Files.readAllBytes(file));
            log.info("Reconciled {}: {} ledger rows, {} bank rows, {} matched, {} mismatches (run {})", yesterday,
                    run.ledgerRows(), run.bankRows(), run.matched(), run.items().size(), run.id());
        } catch (ApiException e) {
            log.warn("Reconciliation for {} skipped: bank file {} is bad ({})", yesterday, file, e.getMessage());
        } catch (Exception e) {
            log.error("Reconciliation for {} failed unexpectedly", yesterday, e);
        }
    }
}
