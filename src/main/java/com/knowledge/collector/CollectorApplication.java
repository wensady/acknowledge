package com.knowledge.collector;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class CollectorApplication {

	public static void main(String[] args) {
		// SystemTray and clipboard monitoring require non-headless mode.
		// Spring Boot sets headless=true by default; override before any AWT class loads.
		SpringApplication app = new SpringApplication(CollectorApplication.class);
		app.setHeadless(false);
		app.run(args);
	}

}
