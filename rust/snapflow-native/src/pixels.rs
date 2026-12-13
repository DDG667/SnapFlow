//! Pure-Rust pixel buffer utilities for zero-copy streaming `screencap`
//! decoding and fast RGBA-to-luminance extraction for ZXing QR scanning.

/// Copies a linear chunk of tightly-packed `RGBA_8888` pixel bytes (`src`) into
/// an arbitrary-stride bitmap pixel buffer (`dst`) starting at linear pixel-byte
/// offset `dst_pixel_byte_offset`.
pub fn copy_rgba_chunk_to_strided(
    src: &[u8],
    dst: &mut [u8],
    width: usize,
    height: usize,
    stride_bytes: usize,
    dst_pixel_byte_offset: usize,
) -> bool {
    if width == 0 || height == 0 {
        return false;
    }
    let Some(row_bytes) = width.checked_mul(4) else {
        return false;
    };
    if stride_bytes < row_bytes {
        return false;
    }
    let Some(total_pixel_bytes) = row_bytes.checked_mul(height) else {
        return false;
    };
    let Some(required_dst) = (height - 1)
        .checked_mul(stride_bytes)
        .and_then(|v| v.checked_add(row_bytes))
    else {
        return false;
    };
    if dst.len() < required_dst {
        return false;
    }
    let Some(end_offset) = dst_pixel_byte_offset.checked_add(src.len()) else {
        return false;
    };
    if end_offset > total_pixel_bytes {
        return false;
    }
    if src.is_empty() {
        return true;
    }

    if stride_bytes == row_bytes {
        dst[dst_pixel_byte_offset..end_offset].copy_from_slice(src);
        return true;
    }

    let mut row = dst_pixel_byte_offset / row_bytes;
    let mut col_byte = dst_pixel_byte_offset % row_bytes;
    let mut src_off = 0usize;

    while src_off < src.len() {
        let take = (row_bytes - col_byte).min(src.len() - src_off);
        let dst_off = row * stride_bytes + col_byte;
        dst[dst_off..dst_off + take].copy_from_slice(&src[src_off..src_off + take]);
        src_off += take;
        col_byte += take;
        if col_byte == row_bytes {
            row += 1;
            col_byte = 0;
        }
    }
    true
}

/// Converts an `RGBA_8888` pixel buffer (with arbitrary row stride) into an
/// 8-bit luminance plane matching ZXing's `RGBLuminanceSource` formula:
/// `(r + 2*g + b) >> 2`.
pub fn extract_luma_from_rgba(
    pixels: &[u8],
    width: usize,
    height: usize,
    stride_bytes: usize,
    out_luma: &mut [u8],
) -> bool {
    if width == 0 || height == 0 {
        return false;
    }
    let Some(row_bytes) = width.checked_mul(4) else {
        return false;
    };
    if stride_bytes < row_bytes {
        return false;
    }
    let Some(required_pixels) = (height - 1)
        .checked_mul(stride_bytes)
        .and_then(|v| v.checked_add(row_bytes))
    else {
        return false;
    };
    let Some(expected_luma) = width.checked_mul(height) else {
        return false;
    };
    if pixels.len() < required_pixels || out_luma.len() != expected_luma {
        return false;
    }

    for y in 0..height {
        let src_row = &pixels[y * stride_bytes..y * stride_bytes + row_bytes];
        let dst_row = &mut out_luma[y * width..(y + 1) * width];
        for (px, dst) in src_row.chunks_exact(4).zip(dst_row.iter_mut()) {
            let r = px[0] as u32;
            let g = px[1] as u32;
            let b = px[2] as u32;
            *dst = ((r + (g << 1) + b) >> 2) as u8;
        }
    }
    true
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn copy_contiguous_chunk_matches_input() {
        let width = 4;
        let height = 3;
        let row_bytes = width * 4;
        let src: Vec<u8> = (0..(row_bytes * height) as u8).collect();
        let mut dst = vec![0u8; row_bytes * height];

        assert!(copy_rgba_chunk_to_strided(
            &src[..20],
            &mut dst,
            width,
            height,
            row_bytes,
            0
        ));
        assert!(copy_rgba_chunk_to_strided(
            &src[20..],
            &mut dst,
            width,
            height,
            row_bytes,
            20
        ));
        assert_eq!(dst, src);
    }

    #[test]
    fn copy_strided_chunk_handles_unaligned_row_splits_and_padding() {
        let width = 3; // 12 pixel bytes/row
        let height = 4;
        let stride = 16; // 4 padding bytes per row
        let row_bytes = width * 4;
        let src: Vec<u8> = (1..=(row_bytes * height) as u8).collect();
        let mut dst = vec![0xEEu8; stride * height];

        // Split src across arbitrary non-row-aligned chunk sizes (7, 13, 11, remainder).
        let splits = [0usize, 7, 20, 31, src.len()];
        for win in splits.windows(2) {
            let start = win[0];
            let end = win[1];
            assert!(copy_rgba_chunk_to_strided(
                &src[start..end],
                &mut dst,
                width,
                height,
                stride,
                start
            ));
        }

        for row in 0..height {
            let src_slice = &src[row * row_bytes..(row + 1) * row_bytes];
            let dst_slice = &dst[row * stride..row * stride + row_bytes];
            assert_eq!(dst_slice, src_slice);
            // Padding bytes must remain untouched.
            assert_eq!(&dst[row * stride + row_bytes..(row + 1) * stride], &[0xEE; 4]);
        }
    }

    #[test]
    fn copy_rejects_out_of_bounds_and_bad_stride() {
        let mut dst = vec![0u8; 32];
        assert!(!copy_rgba_chunk_to_strided(&[1, 2, 3, 4], &mut dst, 2, 2, 4, 0));
        assert!(!copy_rgba_chunk_to_strided(&[1, 2, 3, 4], &mut dst, 2, 2, 8, 13));
        assert!(!copy_rgba_chunk_to_strided(&[1, 2, 3, 4], &mut dst[..8], 2, 2, 8, 0));
    }

    #[test]
    fn extract_luma_handles_padded_stride_and_matches_zxing_formula() {
        let width = 2;
        let height = 2;
        let stride = 12; // 8 valid bytes + 4 pad bytes
        let pixels = vec![
            10, 20, 30, 255, 100, 150, 200, 255, 0xAA, 0xAA, 0xAA, 0xAA,
            0, 255, 0, 255, 255, 0, 255, 255, 0xBB, 0xBB, 0xBB, 0xBB,
        ];
        let mut luma = vec![0u8; width * height];
        assert!(extract_luma_from_rgba(
            &pixels,
            width,
            height,
            stride,
            &mut luma
        ));
        assert_eq!(
            luma,
            vec![
                ((10 + 40 + 30) >> 2) as u8,
                ((100 + 300 + 200) >> 2) as u8,
                ((0 + 510 + 0) >> 2) as u8,
                ((255 + 0 + 255) >> 2) as u8,
            ]
        );
    }

    #[test]
    fn extract_luma_rejects_mismatched_buffer() {
        let pixels = vec![0u8; 16];
        let mut bad_luma = vec![0u8; 3];
        assert!(!extract_luma_from_rgba(&pixels, 2, 2, 8, &mut bad_luma));
    }
}
