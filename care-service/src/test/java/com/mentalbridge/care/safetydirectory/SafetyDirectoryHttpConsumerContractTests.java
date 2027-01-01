package com.mentalbridge.care.safetydirectory;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.springframework.cloud.openfeign.support.SpringMvcContract;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.mentalbridge.care.safetydirectory.SafetyDirectoryContract.Location;
import com.mentalbridge.care.safetydirectory.SafetyDirectoryContract.LookupRequest;
import com.mentalbridge.care.safetydirectory.SafetyDirectoryContract.Trigger;

import feign.Feign;
import feign.jackson.JacksonEncoder;
import feign.jackson.JacksonDecoder;

class SafetyDirectoryHttpConsumerContractTests {
	@Test
	void postsRoundedLocationOnlyInBodyAndDecodesDistanceAndNationwideTail() throws Exception {
		var mapper = new ObjectMapper();
		var requestBody = new AtomicReference<String>();
		var requestPath = new AtomicReference<String>();
		var correlation = new AtomicReference<String>();
		var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.createContext("/api/v1/safety-directory:lookup", exchange -> {
			requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
			requestPath.set(exchange.getRequestURI().toString());
			correlation.set(exchange.getRequestHeaders().getFirst("X-Correlation-Id"));
			var payload = """
					{"state":"RESULTS","wording":"Cơ sở gần vị trí bạn chia sẻ",
					"resolvedProvinceCode":null,"resolvedDistrictCode":null,"entries":[
					{"directoryEntryId":"123e4567-e89b-42d3-a456-426614174000","name":"Synthetic facility",
					"type":"FACILITY","phone":"not-dialable","address":"Synthetic address",
					"coverage":[{"level":"PROVINCE"}],"sourceName":"Synthetic source","sourceReference":"test",
					"reviewedAt":"2026-09-01T00:00:00Z","verifiedAt":"2026-09-01T00:00:00Z","distanceKm":1.25},
					{"directoryEntryId":"223e4567-e89b-42d3-a456-426614174000","name":"Synthetic nationwide",
					"type":"HOTLINE","phone":"not-dialable","address":null,
					"coverage":[{"level":"NATIONWIDE"}],"sourceName":"Synthetic source","sourceReference":"test",
					"reviewedAt":"2026-09-01T00:00:00Z","verifiedAt":"2026-09-01T00:00:00Z","distanceKm":null}]}
					""".getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().set("Content-Type", "application/json");
			exchange.sendResponseHeaders(200, payload.length);
			try (var output = exchange.getResponseBody()) { output.write(payload); }
		});
		server.start();
		try {
			var client = Feign.builder().contract(new SpringMvcContract()).encoder(new JacksonEncoder(mapper))
					.decoder(new JacksonDecoder(mapper)).target(ContentSafetyDirectoryHttpClient.class,
							"http://127.0.0.1:" + server.getAddress().getPort());
			var service = new SafetyDirectoryService(new SafetyDirectoryClient(client,
					Clock.fixed(Instant.parse("2026-09-18T00:00:00Z"), ZoneOffset.UTC)));
			var result = service.lookup(new LookupRequest(Trigger.HELP_NOW, null, null, null,
					new Location(10.77777, 106.66666)), "synthetic-correlation");
			assertThat(mapper.readTree(requestBody.get())).isEqualTo(mapper.readTree(
					"{\"nearLocation\":{\"latitude\":10.78,\"longitude\":106.67}}"));
			assertThat(requestPath.get()).isEqualTo("/api/v1/safety-directory:lookup");
			assertThat(correlation.get()).isEqualTo("synthetic-correlation");
			assertThat(result.state()).isEqualTo(SafetyDirectoryContract.State.RESULTS);
			assertThat(result.entries()).extracting(SafetyDirectoryContract.Entry::distanceKm).containsExactly(1.25, null);
			assertThat(mapper.writeValueAsString(result)).doesNotContain("latitude", "longitude", "10.77777", "106.66666");
		}
		finally { server.stop(0); }
	}
}
