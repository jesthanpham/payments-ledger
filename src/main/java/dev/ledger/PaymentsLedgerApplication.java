package dev.ledger;

import java.time.Clock;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;

@SpringBootApplication
public class PaymentsLedgerApplication {

	public static void main(String[] args) {
		SpringApplication.run(PaymentsLedgerApplication.class, args);
	}

	/** The one place that knows the time, so tests can replace it. */
	@Bean
	Clock clock() {
		return Clock.systemUTC();
	}

}
