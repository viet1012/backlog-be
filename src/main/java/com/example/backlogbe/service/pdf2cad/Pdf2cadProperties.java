package com.example.backlogbe.service.pdf2cad;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.time.Duration;

// =========================================================
// PDF2CAD CONFIG (pdf2cad.*) – cùng kiểu AssistantProperties
//
// pdf2cad.base-url                : server pdf2cad (FastAPI), vd http://192.168.x.x:5020 (có "/" cuối cũng được)
// pdf2cad.connect-timeout-seconds : chờ kết nối
// pdf2cad.read-timeout-seconds    : chờ trả lời (bot dùng LLM, "Dạy bot" chạy OCR có thể lâu); quá -> 504
// pdf2cad.max-upload-mb           : tổng dung lượng 1 lần tải lên (stream thẳng sang pdf2cad, không qua
//                                   spring.servlet.multipart.* nên không ảnh hưởng API upload khác); quá -> 413
// pdf2cad.job-ttl-hours           : BE nhớ job thuộc về ai trong bấy lâu (bằng --ttl của pdf2cad)
// pdf2cad.audit.*                 : nhật ký thao tác (logger "pdf2cad.audit", file JSONL, xem logback-spring.xml)
// Đăng nhập / quyền: dùng chung auth.enforce + @RequirePerm (feature PDF2CAD), không cấu hình riêng ở đây.
//
// Code dùng các hàm resolved*/Duration bên dưới, không tự chuẩn hoá giá trị thô.
// =========================================================
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "pdf2cad")
public class Pdf2cadProperties {

	public static final String DEFAULT_BASE_URL = "http://192.168.122.16:10120";

	private String baseUrl = DEFAULT_BASE_URL;

	private int connectTimeoutSeconds = 5;

	private int readTimeoutSeconds = 300;

	private int maxUploadMb = 200;

	private int jobTtlHours = 24;

	private Audit audit = new Audit();

	// pdf2cad.audit.* – file audit JSONL (logger "pdf2cad.audit", appender trong logback-spring.xml)
	@Getter
	@Setter
	public static class Audit {

		// false -> không ghi nhật ký
		private boolean enabled = true;

		// Thư mục file (logback đọc trực tiếp key này); file: <dir>/pdf2cad-audit-yyyy-MM-dd.jsonl
		private String dir = "logs/pdf2cad";
	}

	// Trống -> DEFAULT_BASE_URL; bỏ "/" ở cuối
	public String resolvedBaseUrl() {
		String url = baseUrl == null || baseUrl.isBlank() ? DEFAULT_BASE_URL : baseUrl.trim();
		return url.replaceAll("/+$", "");
	}

	public Duration connectTimeout() {
		return Duration.ofSeconds(Math.max(1, connectTimeoutSeconds));
	}

	public Duration readTimeout() {
		return Duration.ofSeconds(Math.max(1, readTimeoutSeconds));
	}

	public long maxUploadBytes() {
		return (long) Math.max(1, maxUploadMb) * 1024 * 1024;
	}

	// Tối thiểu 1 giờ
	public Duration jobTtl() {
		return Duration.ofHours(Math.max(1, jobTtlHours));
	}
}
