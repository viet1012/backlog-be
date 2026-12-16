package com.example.backlogbe.service.machinelocator;

import com.example.backlogbe.dto.machinelocator.MachineLocatorFloorDto;
import com.example.backlogbe.dto.machinelocator.MachineLocatorFloorSummaryDto;
import com.example.backlogbe.dto.machinelocator.MachineLocatorMachineDto;
import com.example.backlogbe.dto.machinelocator.SpatrolExportResultDto;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

// =========================================================
// XUẤT LAYOUT MÁY CHO APP S-PATROL
//
// POST /api/machine-locator/export-spatrol (MACHINE_LOCATOR X).
// BE S-Patrol phục vụ thư mục spatrol-layout.out-dir qua GET /api/machine-layout/{file};
// định dạng phải khớp chính xác đặc tả (không sửa được BE/app S-Patrol).
//
// Mỗi floor (thứ tự GET /floors = floor_id):
//   <id>.png           ảnh gốc, ghi nguyên bytes
//   <id>_overview.png  min-pool grayscale (SpatrolOverviewRenderer)
//   <id>.json          {id,name,title,version,crop,image,imageSize,overview,overviewSize,m}
// index.json ghi sau cùng.
//
// - Chỉ ghi file cấp gốc, tên [A-Za-z0-9_-]+.(json|png); không xoá file khác.
// - Ghi <tên>.tmp rồi rename đè (BE S-Patrol có thể đang đọc file).
// - Dựng xong mọi floor rồi mới ghi: lỗi ở floor nào thì không ghi gì.
//
// Ảnh gốc: imageUrl của floor
//   data:image/png;base64,...  -> giải base64
//   http(s)://...              -> tải về
//   đường dẫn tương đối        -> nối với spatrol-layout.image-base (thư mục hoặc URL gốc FE)
// =========================================================
@Slf4j
@Service
public class SpatrolLayoutExportService {

	private static final Pattern ID_PATTERN = Pattern.compile("^[A-Za-z0-9_-]+$");

	private static final Pattern FILE_PATTERN = Pattern.compile("^[A-Za-z0-9_-]+\\.(json|png)$");

	private static final byte[] PNG_SIGNATURE = {(byte) 137, 80, 78, 71, 13, 10, 26, 10};

	private static final String DATA_PNG_PREFIX = "data:image/png;base64,";

	private static final int OVERVIEW_MAX_WIDTH = 1800;

	private static final int MOVE_RETRIES = 20;


	private final MachineLocatorService machineLocatorService;

	private final ObjectMapper objectMapper;

	private final String outDir;

	private final String imageBase;

	private final HttpClient http =
			HttpClient.newBuilder()
					.connectTimeout(Duration.ofSeconds(5))
					.followRedirects(HttpClient.Redirect.NORMAL)
					.build();


	public SpatrolLayoutExportService(
			MachineLocatorService machineLocatorService,
			ObjectMapper objectMapper,
			@Value("${spatrol-layout.out-dir:D:/Viet/Backlog/spatrol/machine-layout}") String outDir,
			@Value("${spatrol-layout.image-base:}") String imageBase
	) {
		this.machineLocatorService = machineLocatorService;
		this.objectMapper = objectMapper;
		this.outDir = outDir.trim();
		this.imageBase = imageBase.trim();
	}


	private record Built(
			MachineLocatorFloorDto floor,
			byte[] image,
			SpatrolOverviewRenderer.Result overview,
			Map<String, Object> json,
			int imageW,
			int imageH,
			int machines
	) {
	}


	// =========================================================
	// EXPORT
	// =========================================================

	// synchronized: 2 lần bấm cùng lúc không ghi chồng .tmp của nhau
	public synchronized SpatrolExportResultDto exportAll() {

		Path dir = Paths.get(outDir).toAbsolutePath().normalize();

		List<Built> built = new ArrayList<>();
		Set<String> ids = new HashSet<>();

		for (MachineLocatorFloorSummaryDto summary : machineLocatorService.getFloors()) {

			MachineLocatorFloorDto floor = machineLocatorService.getFloor(summary.id());

			if (floor.id() == null || !ID_PATTERN.matcher(floor.id()).matches()) {
				throw exportError("Floor id '" + floor.id() + "' is invalid, only [A-Za-z0-9_-] allowed.");
			}

			if (!ids.add(floor.id())) {
				throw exportError("Duplicate floor id " + floor.id() + ".");
			}

			built.add(build(floor));
		}

		if (built.isEmpty()) {
			throw exportError("No floor to export.");
		}

		try {
			Files.createDirectories(dir);
		} catch (IOException ex) {
			throw exportError("Cannot create output folder " + dir + ": " + ex.getMessage());
		}

		List<SpatrolExportResultDto.Layout> layouts = new ArrayList<>();
		List<Map<String, Object>> index = new ArrayList<>();

		for (Built b : built) {

			String id = b.floor().id();

			writeAtomic(dir, id + ".png", b.image());
			writeAtomic(dir, id + "_overview.png", b.overview().png());
			writeAtomic(dir, id + ".json", toJsonBytes(b.json()));

			layouts.add(new SpatrolExportResultDto.Layout(
					id,
					b.floor().name(),
					b.machines(),
					List.of(b.imageW(), b.imageH()),
					List.of(b.overview().width(), b.overview().height()),
					b.floor().version()
			));

			Map<String, Object> entry = new LinkedHashMap<>();
			entry.put("id", id);
			entry.put("name", b.floor().name());
			entry.put("asset", id + ".json");
			index.add(entry);

			log.info("S-Patrol export: {}: {} machines, image {}x{}, v{}",
					id, b.machines(), b.imageW(), b.imageH(), b.floor().version());
		}

		// index.json sau cùng, khi mọi file trên đã ghi xong
		writeAtomic(dir, "index.json", toJsonBytes(index));

		log.info("S-Patrol export: index.json {} layouts -> {}", index.size(), dir);

		return new SpatrolExportResultDto(dir.toString(), layouts);
	}


	// =========================================================
	// BUILD 1 FLOOR
	// =========================================================

	private Built build(MachineLocatorFloorDto floor) {

		String id = floor.id();

		if (floor.name() == null || floor.name().isBlank()) {
			throw exportError(id + ": name is missing.");
		}

		List<Object> crop = cropOf(floor);

		byte[] image = loadImage(id, floor.imageUrl());

		int imageW = readInt(image, 16);
		int imageH = readInt(image, 20);

		SpatrolOverviewRenderer.Result overview;

		try {
			overview = SpatrolOverviewRenderer.render(image, OVERVIEW_MAX_WIDTH);
		} catch (IOException ex) {
			throw exportError(id + ": cannot decode layout image: " + ex.getMessage());
		}

		Map<String, Object> machines = new LinkedHashMap<>();

		if (floor.m() != null) {
			for (Map.Entry<String, MachineLocatorMachineDto> e : floor.m().entrySet()) {
				machines.put(e.getKey(), machineOf(id, e.getKey(), e.getValue()));
			}
		}

		Map<String, Object> json = new LinkedHashMap<>();
		json.put("id", id);
		json.put("name", floor.name());
		json.put("title", floor.drawingTitle() != null && !floor.drawingTitle().isBlank() ? floor.drawingTitle() : floor.name());
		json.put("version", floor.version());
		json.put("crop", crop);
		json.put("image", id + ".png");
		json.put("imageSize", List.of(imageW, imageH));
		json.put("overview", id + "_overview.png");
		json.put("overviewSize", List.of(readInt(overview.png(), 16), readInt(overview.png(), 20)));
		json.put("m", machines);

		return new Built(floor, image, overview, json, imageW, imageH, machines.size());
	}

	private List<Object> cropOf(MachineLocatorFloorDto floor) {

		JsonNode crop = floor.crop();

		if (crop == null || !crop.isArray() || crop.size() != 4) {
			throw exportError(floor.id() + ": crop must be [x, y, w, h].");
		}

		List<Object> out = new ArrayList<>(4);

		for (JsonNode v : crop) {

			if (!v.isNumber()) {
				throw exportError(floor.id() + ": crop must be [x, y, w, h].");
			}

			out.add(num(v.doubleValue()));
		}

		return out;
	}

	// Chỉ giữ b (bắt buộc) và p (nếu có); bỏ field editor (fit, u, src, r)
	private Map<String, Object> machineOf(String floorId, String code, MachineLocatorMachineDto m) {

		if (m == null || m.b() == null || m.b().isEmpty()) {
			throw exportError(floorId + ": machine " + code + " has no boxes.");
		}

		List<Object> boxes = new ArrayList<>(m.b().size());

		for (List<Double> box : m.b()) {

			if (box == null || box.size() < 4) {
				throw exportError(floorId + ": machine " + code + " has an invalid box.");
			}

			List<Object> b = new ArrayList<>(4);

			for (int i = 0; i < 4; i++) {
				b.add(num(box.get(i)));
			}

			boxes.add(b);
		}

		Map<String, Object> out = new LinkedHashMap<>();
		out.put("b", boxes);

		if (m.p() != null && m.p().isArray()) {
			out.put("p", plain(m.p()));
		}

		return out;
	}

	// JsonNode -> List / số đã làm tròn / null
	private Object plain(JsonNode node) {

		if (node == null || node.isNull()) {
			return null;
		}

		if (node.isNumber()) {
			return num(node.doubleValue());
		}

		if (node.isArray()) {

			List<Object> out = new ArrayList<>(node.size());

			node.forEach(child -> out.add(plain(child)));

			return out;
		}

		throw exportError("Unexpected value in polygon data: " + node.getNodeType());
	}

	// Làm tròn tối đa 2 số lẻ; số nguyên ghi không có ".0" (giống JSON.stringify)
	private static Object num(Double value) {

		if (value == null || !Double.isFinite(value)) {
			throw exportError("Coordinate must be a finite number.");
		}

		double r = Math.round(value * 100) / 100.0;

		if (r == Math.rint(r) && Math.abs(r) < 1e15) {
			return (long) r;
		}

		return r;
	}


	// =========================================================
	// ẢNH GỐC
	// =========================================================

	private byte[] loadImage(String floorId, String url) {

		if (url == null || url.isBlank()) {
			throw exportError(floorId + ": imageUrl is empty.");
		}

		String u = url.trim();
		byte[] bytes;

		if (u.startsWith("data:")) {

			if (!u.startsWith(DATA_PNG_PREFIX)) {
				throw exportError(floorId + ": imageUrl must be data:image/png;base64,...");
			}

			try {
				bytes = Base64.getMimeDecoder().decode(u.substring(DATA_PNG_PREFIX.length()));
			} catch (IllegalArgumentException ex) {
				throw exportError(floorId + ": imageUrl has invalid base64.");
			}

		} else if (u.matches("(?i)^https?://.*")) {

			bytes = httpGet(floorId, URI.create(u));

		} else {

			bytes = loadRelative(floorId, u);
		}

		if (bytes.length < 24
				|| !Arrays.equals(Arrays.copyOf(bytes, 8), PNG_SIGNATURE)
				|| !"IHDR".equals(new String(bytes, 12, 4, StandardCharsets.ISO_8859_1))) {
			throw exportError(floorId + ": layout image is not a PNG.");
		}

		return bytes;
	}

	private byte[] loadRelative(String floorId, String url) {

		if (imageBase.isEmpty()) {
			throw exportError(floorId + ": imageUrl '" + url
					+ "' is relative; set spatrol-layout.image-base (FE public folder or FE base URL).");
		}

		// bỏ query/hash và "/" đầu, giống FE: BASE_URL + url
		String rel = url.replaceFirst("[?#].*$", "").replaceFirst("^/+", "");

		if (imageBase.matches("(?i)^https?://.*")) {
			String base = imageBase.endsWith("/") ? imageBase : imageBase + "/";
			return httpGet(floorId, URI.create(base).resolve(rel));
		}

		Path base = Paths.get(imageBase).toAbsolutePath().normalize();
		Path file = base.resolve(rel).normalize();

		if (!file.startsWith(base)) {
			throw exportError(floorId + ": imageUrl points outside spatrol-layout.image-base.");
		}

		try {
			return Files.readAllBytes(file);
		} catch (IOException ex) {
			throw exportError(floorId + ": cannot read layout image " + file + ": " + ex.getMessage());
		}
	}

	private byte[] httpGet(String floorId, URI uri) {

		try {
			HttpResponse<byte[]> res = http.send(
					HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(60)).GET().build(),
					HttpResponse.BodyHandlers.ofByteArray()
			);

			if (res.statusCode() != 200) {
				throw exportError(floorId + ": GET " + uri + " -> HTTP " + res.statusCode());
			}

			return res.body();

		} catch (IOException ex) {
			throw exportError(floorId + ": cannot download " + uri + ": " + ex.getMessage());
		} catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			throw exportError(floorId + ": download interrupted.");
		}
	}

	private static int readInt(byte[] b, int at) {
		return ((b[at] & 0xFF) << 24) | ((b[at + 1] & 0xFF) << 16) | ((b[at + 2] & 0xFF) << 8) | (b[at + 3] & 0xFF);
	}


	// =========================================================
	// GHI AN TOÀN
	// =========================================================

	private byte[] toJsonBytes(Object value) {
		try {
			// UTF-8, không BOM, 1 dòng
			return objectMapper.writer().without(SerializationFeature.INDENT_OUTPUT).writeValueAsBytes(value);
		} catch (JsonProcessingException ex) {
			throw new UncheckedIOException(ex);
		}
	}

	private void writeAtomic(Path dir, String name, byte[] data) {

		if (!FILE_PATTERN.matcher(name).matches()) {
			throw exportError("Invalid output file name: " + name);
		}

		Path target = dir.resolve(name);
		Path tmp = dir.resolve(name + ".tmp");

		try {
			Files.write(tmp, data);
		} catch (IOException ex) {
			throw exportError("Cannot write " + tmp + ": " + ex.getMessage());
		}

		// Windows: rename có thể bị từ chối khi BE S-Patrol đang đọc file -> thử lại
		for (int attempt = 0; ; attempt++) {
			try {
				move(tmp, target);
				return;
			} catch (FileSystemException ex) {
				if (attempt >= MOVE_RETRIES) {
					deleteQuietly(tmp);
					throw exportError("Cannot replace " + target + ": " + ex.getMessage());
				}
				sleep(100L * (attempt + 1));
			} catch (IOException ex) {
				deleteQuietly(tmp);
				throw exportError("Cannot replace " + target + ": " + ex.getMessage());
			}
		}
	}

	private static void move(Path tmp, Path target) throws IOException {
		try {
			Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
		} catch (AtomicMoveNotSupportedException ex) {
			Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
		}
	}

	private static void deleteQuietly(Path p) {
		try {
			Files.deleteIfExists(p);
		} catch (IOException ignored) {
			// bỏ qua
		}
	}

	private static void sleep(long ms) {
		try {
			Thread.sleep(ms);
		} catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			throw exportError("Export interrupted.");
		}
	}

	// 422 + message: lỗi cấu hình / dữ liệu, cần hiện cho người bấm xuất (5xx bị handler giấu nội dung)
	private static ResponseStatusException exportError(String message) {
		return new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, message);
	}
}
