package com.example.backlogbe.service.costmonitoring;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

// =========================================================
// CHÉP FILE OT MỚI NHẤT TRƯỚC KHI ĐỌC (BE chạy trong Docker)
//
// Container không đọc được share \\192.168.0.6 → file được robocopy (copy.cmd) về thư mục bind-mount.
// Trước đây copy chỉ chạy theo lịch Task Scheduler; giờ BE gọi Cost OT agent trên máy host
// (tools/cost-ot-agent, nghe 127.0.0.1:9110) để chạy copy.cmd ngay khi người dùng bấm "Lấy từ server".
//
// cost-monitoring.ot.refresh-url trống = tắt (BE chạy Windows đọc thẳng UNC thì không cần).
// Agent lỗi / không chạy: KHÔNG chặn nạp – vẫn đọc bản copy đang có, trả cảnh báo cho FE.
// =========================================================
@Slf4j
@Component
public class CostOtShareRefresher {

	// ok = file trên đĩa là bản mới nhất (đã chép, hoặc server chưa đổi); message hiện cho người dùng khi !ok
	public record Outcome(boolean ok, boolean copied, String message) {
	}

	private final String refreshUrl;
	private final Duration timeout;
	private final ObjectMapper objectMapper;
	private final HttpClient http;

	public CostOtShareRefresher(
			// vd http://host.docker.internal:9110/copy
			@Value("${cost-monitoring.ot.refresh-url:}") String refreshUrl,
			@Value("${cost-monitoring.ot.refresh-timeout-ms:60000}") long timeoutMs,
			ObjectMapper objectMapper
	) {
		this.refreshUrl = refreshUrl == null ? "" : refreshUrl.trim();
		this.timeout = Duration.ofMillis(Math.max(1000, timeoutMs));
		this.objectMapper = objectMapper;
		this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
	}

	public boolean enabled() {
		return !refreshUrl.isEmpty();
	}

	// Gọi agent chạy copy.cmd và chờ xong. Không ném lỗi.
	public Outcome refresh() {

		if (!enabled()) {
			return new Outcome(true, false, null);
		}

		long start = System.nanoTime();

		try {
			HttpRequest request = HttpRequest.newBuilder(URI.create(refreshUrl))
					.timeout(timeout)
					.POST(HttpRequest.BodyPublishers.noBody())
					.build();

			HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
			JsonNode body = objectMapper.readTree(response.body());

			boolean ok = response.statusCode() == 200 && body.path("ok").asBoolean(false);
			boolean copied = body.path("copied").asBoolean(false);
			String message = body.path("message").asText("");

			log.info("cost-monitoring ot refresh: ok={} copied={} exitCode={} durationMs={}",
					ok, copied, body.path("exitCode").asInt(-1), (System.nanoTime() - start) / 1_000_000);

			return ok
					? new Outcome(true, copied, null)
					: new Outcome(false, false, "Không chép được file mới từ server: " + message
							+ " Đang dùng bản copy lần trước.");

		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return unreachable(e);
		} catch (Exception e) {
			return unreachable(e);
		}
	}

	private Outcome unreachable(Exception e) {
		log.warn("cost-monitoring ot refresh failed ({})", e.getClass().getSimpleName());
		return new Outcome(false, false,
				"Không gọi được Cost OT agent trên máy chủ (chạy D:\\Viet\\Backlog\\cost-ot-agent\\start-agent.cmd)."
						+ " Đang dùng bản copy lần trước.");
	}
}
