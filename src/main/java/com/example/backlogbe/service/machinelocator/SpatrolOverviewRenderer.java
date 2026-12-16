package com.example.backlogbe.service.machinelocator;

import javax.imageio.ImageIO;
import java.awt.color.ColorSpace;
import java.awt.image.BufferedImage;
import java.awt.image.ColorModel;
import java.awt.image.Raster;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;

// =========================================================
// ẢNH OVERVIEW CHO S-PATROL (không phụ thuộc Spring)
//
// - Rộng w = min(maxWidth, W), cao h = round(H * w / W).
// - Pixel đích = pixel TỐI NHẤT (min-pool) trong ô của ảnh gốc:
//   x0 = floor(x*W/w), x1 = max(x0+1, floor((x+1)*W/w)), tương tự y.
// - Độ sáng pixel gốc: lum = (r+g+b)/3, trộn lên nền trắng theo alpha:
//   L = round(255 - a*(255 - lum)/255).
// - PNG palette: ImageIO tự tra PLTE/tRNS (IndexColorModel), không dùng chỉ số màu.
// - Ra PNG grayscale 8-bit.
//
// Cùng thuật toán với backlog-web scripts/machine-locator/export-spatrol.mjs.
// =========================================================
public final class SpatrolOverviewRenderer {

	private SpatrolOverviewRenderer() {
	}

	public record Result(byte[] png, int width, int height) {
	}

	public static Result render(byte[] sourcePng, int maxWidth) throws IOException {

		BufferedImage src = ImageIO.read(new ByteArrayInputStream(sourcePng));

		if (src == null) {
			throw new IOException("Not a readable PNG image.");
		}

		int W = src.getWidth();
		int H = src.getHeight();
		int w = Math.min(maxWidth, W);
		int h = (int) Math.round((double) H * w / W);

		byte[] lum = luminance(src);

		int[][] xs = cells(w, W);
		int[][] ys = cells(h, H);

		BufferedImage out = new BufferedImage(w, h, BufferedImage.TYPE_BYTE_GRAY);
		byte[] row = new byte[w];

		for (int y = 0; y < h; y++) {

			for (int x = 0; x < w; x++) {

				int v = 255;

				for (int sy = ys[0][y]; sy < ys[1][y] && v > 0; sy++) {

					int base = sy * W;

					for (int sx = xs[0][x]; sx < xs[1][x]; sx++) {

						int l = lum[base + sx] & 0xFF;

						if (l < v) {
							v = l;
						}
					}
				}

				row[x] = (byte) v;
			}

			out.getRaster().setDataElements(0, y, w, 1, row);
		}

		ByteArrayOutputStream buf = new ByteArrayOutputStream();

		if (!ImageIO.write(out, "png", buf)) {
			throw new IOException("No PNG writer available.");
		}

		return new Result(buf.toByteArray(), w, h);
	}

	// [x0[], x1[]] cho n ô đích trên N pixel gốc
	private static int[][] cells(int n, int N) {

		int[] a = new int[n];
		int[] b = new int[n];

		for (int k = 0; k < n; k++) {
			a[k] = (int) Math.floor((double) k * N / n);
			b[k] = Math.max(a[k] + 1, (int) Math.floor((double) (k + 1) * N / n));
		}

		return new int[][]{a, b};
	}

	private static byte[] luminance(BufferedImage src) {

		int W = src.getWidth();
		int H = src.getHeight();
		byte[] lum = new byte[W * H];
		ColorModel cm = src.getColorModel();

		// Ảnh xám: đọc mẫu thô (getRGB của ảnh xám đổi gamma -> sai độ sáng)
		if (cm.getColorSpace().getType() == ColorSpace.TYPE_GRAY
				&& !(cm instanceof java.awt.image.IndexColorModel)) {

			Raster r = src.getRaster();
			int bands = r.getNumBands();
			double grayMax = (1 << cm.getComponentSize(0)) - 1;
			double alphaMax = bands > 1 ? (1 << cm.getComponentSize(1)) - 1 : 1;
			int[] g = new int[W];
			int[] a = new int[W];

			for (int y = 0; y < H; y++) {

				r.getSamples(0, y, W, 1, 0, g);

				if (bands > 1) {
					r.getSamples(0, y, W, 1, 1, a);
				}

				for (int x = 0; x < W; x++) {
					int gray = (int) Math.round(g[x] * 255 / grayMax);
					int alpha = bands > 1 ? (int) Math.round(a[x] * 255 / alphaMax) : 255;
					lum[y * W + x] = (byte) blend(gray, gray, gray, alpha);
				}
			}

			return lum;
		}

		int[] argb = new int[W];

		for (int y = 0; y < H; y++) {

			src.getRGB(0, y, W, 1, argb, 0, W);

			for (int x = 0; x < W; x++) {
				int p = argb[x];
				lum[y * W + x] = (byte) blend((p >> 16) & 0xFF, (p >> 8) & 0xFF, p & 0xFF, (p >>> 24) & 0xFF);
			}
		}

		return lum;
	}

	private static int blend(int r, int g, int b, int a) {

		double l = (r + g + b) / 3.0;

		return (int) Math.round(255 - a * (255 - l) / 255);
	}
}
