//! Pure-Rust frame signature extraction, alignment matching, and seam selection
//! engine for SnapFlow vertical scroll stitching.

pub const DEFAULT_COLS: usize = 128;
const MIN_AVAILABLE_HEIGHT: usize = 180;
const MIN_ACTIVE_HEIGHT: usize = 200;
const MIN_SCROLL: usize = 12;
const COARSE_STEP: usize = 4;
const FINE_RADIUS: usize = 5;
const MIN_SEPARATION_PX: usize = 20;
const STATIC_FULL_DIFF: f64 = 1.5;
const STATIC_ROW_TOL: f64 = 4.0;
const TRUNC_ERR_CAP: f64 = 30.0;
const INLIER_ERR_TOL: f64 = 8.0;
const MIN_BAND_ROWS: usize = 10;

pub struct FrameSignatureRef<'a> {
    pub height: usize,
    pub cols: usize,
    pub rgb: &'a [u8],
    pub row_energy: &'a [i32],
}

impl<'a> FrameSignatureRef<'a> {
    pub fn is_valid(&self) -> bool {
        self.cols > 0
            && self.row_energy.len() == self.height
            && self.rgb.len() == self.height.saturating_mul(self.cols).saturating_mul(3)
    }
}

#[derive(Debug, Clone, Copy, PartialEq)]
pub enum MatchOutcome {
    Matched {
        delta_y: usize,
        cut_y: usize,
        active_top: usize,
        active_bottom: usize,
        score: f64,
        inlier_ratio: f64,
    },
    Static,
    ScrolledUp,
    NoMatchMoved,
}

#[derive(Debug, Clone, Copy)]
struct FineStats {
    trimmed_score: f64,
    static_score: f64,
    inlier_ratio: f64,
    textured_inliers: usize,
    textured_total: usize,
}

impl FineStats {
    #[inline]
    fn textured_inlier_ratio(&self) -> f64 {
        if self.textured_total > 0 {
            self.textured_inliers as f64 / self.textured_total as f64
        } else {
            1.0
        }
    }
}

#[derive(Default)]
struct ScratchBuffers {
    errs: Vec<f64>,
    static_errs: Vec<f64>,
}

/// Extracts 128-column RGB signatures and per-row horizontal gradient energy
/// directly from an `RGBA_8888` pixel buffer (with arbitrary row stride).
pub fn extract_signature_from_rgba(
    pixels: &[u8],
    width: usize,
    height: usize,
    stride_bytes: usize,
    cols: usize,
    out_rgb: &mut [u8],
    out_energy: &mut [i32],
) -> bool {
    if width == 0 || height == 0 || cols == 0 {
        return false;
    }
    let min_row_bytes = match width.checked_mul(4) {
        Some(v) => v,
        None => return false,
    };
    if stride_bytes < min_row_bytes {
        return false;
    }
    let required_pixels = match (height - 1).checked_mul(stride_bytes).and_then(|v| v.checked_add(min_row_bytes)) {
        Some(v) => v,
        None => return false,
    };
    let expected_rgb = match height.checked_mul(cols).and_then(|v| v.checked_mul(3)) {
        Some(v) => v,
        None => return false,
    };
    if pixels.len() < required_pixels || out_rgb.len() != expected_rgb || out_energy.len() != height {
        return false;
    }

    let margin_x = (((width as f32) * 0.04 + 0.5).floor().max(0.0) as usize).min(width / 4);
    let usable_w = width.saturating_sub(2 * margin_x).max(1);
    let denom = cols.saturating_sub(1).max(1) as u64;
    let max_x = width - 1;

    let mut xs_stack = [0usize; DEFAULT_COLS];
    let mut xs_heap = Vec::new();
    let xs: &mut [usize] = if cols <= DEFAULT_COLS {
        &mut xs_stack[..cols]
    } else {
        xs_heap.resize(cols, 0);
        &mut xs_heap
    };
    for (c, slot) in xs.iter_mut().enumerate() {
        let offset = ((c as u64 * (usable_w - 1) as u64) / denom) as usize;
        *slot = (margin_x + offset).min(max_x) * 4;
    }

    let row_rgb_len = cols * 3;
    for y in 0..height {
        let row = &pixels[y * stride_bytes..y * stride_bytes + min_row_bytes];
        let out_row = &mut out_rgb[y * row_rgb_len..(y + 1) * row_rgb_len];
        let mut energy_sum: i32 = 0;
        let mut prev_r: u8 = 0;
        let mut prev_g: u8 = 0;
        let mut prev_b: u8 = 0;

        for (c, &px_off) in xs.iter().enumerate() {
            let r = row[px_off];
            let g = row[px_off + 1];
            let b = row[px_off + 2];
            let dst = c * 3;
            out_row[dst] = r;
            out_row[dst + 1] = g;
            out_row[dst + 2] = b;
            if c > 0 {
                let d = r.abs_diff(prev_r) as i32
                    + g.abs_diff(prev_g) as i32
                    + b.abs_diff(prev_b) as i32;
                energy_sum += d / 3;
            }
            prev_r = r;
            prev_g = g;
            prev_b = b;
        }
        out_energy[y] = if cols > 1 {
            energy_sum / (cols as i32 - 1)
        } else {
            0
        };
    }

    true
}

pub fn match_frames(
    prev: &FrameSignatureRef<'_>,
    curr: &FrameSignatureRef<'_>,
    safe_top: usize,
    safe_bottom: usize,
) -> MatchOutcome {
    if !prev.is_valid() || !curr.is_valid() || prev.cols != curr.cols {
        return MatchOutcome::NoMatchMoved;
    }

    let max_h = prev.height.min(curr.height);
    let top = safe_top.min(max_h);
    let bottom = safe_bottom.clamp(top, max_h);
    let avail_h = bottom - top;
    if avail_h < MIN_AVAILABLE_HEIGHT {
        return MatchOutcome::NoMatchMoved;
    }

    // 1. Quick global static check.
    let quick_diff = range_diff(prev, curr, top, bottom, 4, 2);
    if quick_diff < STATIC_FULL_DIFF {
        return MatchOutcome::Static;
    }

    // 2. Detect fixed top header and fixed bottom bar.
    let max_top_scan = top + ((avail_h as f64) * 0.35) as usize;
    let mut static_top_end = top;
    while static_top_end < max_top_scan
        && row_diff(prev, static_top_end, curr, static_top_end, 1) <= STATIC_ROW_TOL
    {
        static_top_end += 1;
    }

    let min_bottom_scan = bottom - ((avail_h as f64) * 0.30) as usize;
    let mut static_bottom_start = bottom;
    while static_bottom_start > min_bottom_scan
        && row_diff(prev, static_bottom_start - 1, curr, static_bottom_start - 1, 1) <= STATIC_ROW_TOL
    {
        static_bottom_start -= 1;
    }

    let (active_top, active_bottom) = if static_bottom_start.saturating_sub(static_top_end) >= MIN_ACTIVE_HEIGHT {
        (static_top_end, static_bottom_start)
    } else {
        (top, bottom)
    };
    let active_h = active_bottom - active_top;
    let min_overlap = 120usize.max(((active_h as f64) * 0.12) as usize);
    let max_shift = match active_h.checked_sub(min_overlap) {
        Some(v) if v >= MIN_SCROLL => v,
        _ => return check_static_fallback(prev, curr, top, bottom),
    };

    // 3. Coarse global shift search with truncated L1 error.
    let mut coarse_candidates = Vec::with_capacity((max_shift - MIN_SCROLL) / COARSE_STEP + 2);
    let mut d = MIN_SCROLL;
    while d <= max_shift {
        let overlap_h = active_bottom - (active_top + d);
        let stride = (overlap_h / 28).max(1);
        let mut sum = 0.0;
        let mut count = 0usize;
        let mut y = active_top + d;
        while y < active_bottom {
            let err = row_diff(prev, y, curr, y - d, 4);
            sum += err.min(TRUNC_ERR_CAP);
            count += 1;
            y += stride;
        }
        if count > 0 {
            coarse_candidates.push((d, sum / count as f64));
        }
        d += COARSE_STEP;
    }

    coarse_candidates.sort_by(|a, b| a.1.total_cmp(&b.1));
    let mut top_seeds: Vec<usize> = Vec::with_capacity(4);
    for &(shift, _) in &coarse_candidates {
        if top_seeds.iter().all(|&s| s.abs_diff(shift) >= MIN_SEPARATION_PX) {
            top_seeds.push(shift);
            if top_seeds.len() == 4 {
                break;
            }
        }
    }

    // 4. Fine 1px refinement around top 4 distinct seeds (reusing scratch buffers).
    let mut scratch = ScratchBuffers::default();
    let mut seen = vec![false; max_shift + 1];
    let mut evaluated: Vec<(usize, FineStats)> = Vec::with_capacity(top_seeds.len() * (2 * FINE_RADIUS + 1));

    for &seed in &top_seeds {
        let lo = seed.saturating_sub(FINE_RADIUS).max(MIN_SCROLL);
        let hi = (seed + FINE_RADIUS).min(max_shift);
        for shift in lo..=hi {
            if !seen[shift] {
                seen[shift] = true;
                let stats = evaluate_overlap(
                    prev,
                    curr,
                    active_top + shift,
                    active_bottom,
                    -(shift as isize),
                    &mut scratch,
                );
                evaluated.push((shift, stats));
            }
        }
    }

    if let Some(&(best_shift, best)) = evaluated.iter().min_by(|a, b| a.1.trimmed_score.total_cmp(&b.1.trimmed_score)) {
        let second_best_score = evaluated
            .iter()
            .filter(|&&(shift, _)| shift.abs_diff(best_shift) > MIN_SEPARATION_PX)
            .map(|&(_, stats)| stats.trimmed_score)
            .fold(f64::MAX, f64::min);

        let score_ok = best.trimmed_score <= 7.0 || (best.trimmed_score <= 9.5 && best.inlier_ratio >= 0.82);
        let inliers_ok = best.inlier_ratio >= 0.65;
        let texture_ok = if best.textured_total >= 6 {
            best.textured_inliers >= 4 && best.textured_inlier_ratio() >= 0.50
        } else {
            best.trimmed_score <= 3.0 && best.inlier_ratio >= 0.85
        };
        let beats_static = (best.static_score - best.trimmed_score >= 2.5)
            || (best.inlier_ratio >= 0.85 && best.static_score >= 4.0);
        let unique_ok = (second_best_score - best.trimmed_score >= 2.0)
            || (best.inlier_ratio >= 0.90 && best.trimmed_score <= 2.5);

        if score_ok && inliers_ok && texture_ok && beats_static && unique_ok {
            let cut_y = select_cut_y(prev, curr, active_top, active_bottom, best_shift);
            return MatchOutcome::Matched {
                delta_y: best_shift,
                cut_y,
                active_top,
                active_bottom,
                score: best.trimmed_score,
                inlier_ratio: best.inlier_ratio,
            };
        }
    }

    // 5. Fallback static check.
    if is_mostly_static(prev, curr, top, bottom)
        || has_micro_shift_static(prev, curr, active_top, active_bottom, &mut scratch)
    {
        return MatchOutcome::Static;
    }

    // 6. Check if the user scrolled upward instead of downward.
    if detect_scrolled_up(prev, curr, active_top, active_bottom, &mut scratch) {
        return MatchOutcome::ScrolledUp;
    }

    MatchOutcome::NoMatchMoved
}

fn evaluate_overlap(
    prev: &FrameSignatureRef<'_>,
    curr: &FrameSignatureRef<'_>,
    y_start: usize,
    y_end: usize,
    curr_offset: isize,
    scratch: &mut ScratchBuffers,
) -> FineStats {
    scratch.errs.clear();
    scratch.static_errs.clear();

    let mut inliers = 0usize;
    let mut textured_inliers = 0usize;
    let mut textured_total = 0usize;

    let mut y = y_start;
    while y < y_end {
        let curr_y = (y as isize + curr_offset) as usize;
        let e = row_diff(prev, y, curr, curr_y, 1);
        let se = row_diff(prev, y, curr, y, 1);
        scratch.errs.push(e);
        scratch.static_errs.push(se);
        let is_textured = prev.row_energy[y] >= 3;
        if is_textured {
            textured_total += 1;
        }
        if e <= INLIER_ERR_TOL {
            inliers += 1;
            if is_textured {
                textured_inliers += 1;
            }
        }
        y += 3;
    }

    let n = scratch.errs.len();
    if n == 0 {
        return FineStats {
            trimmed_score: f64::MAX,
            static_score: 0.0,
            inlier_ratio: 0.0,
            textured_inliers: 0,
            textured_total: 0,
        };
    }

    let trimmed_count = ((n as f64) * 0.85).floor().max(1.0) as usize;
    let nth = trimmed_count - 1;
    scratch.errs.select_nth_unstable_by(nth, |a, b| a.total_cmp(b));
    scratch.static_errs.select_nth_unstable_by(nth, |a, b| a.total_cmp(b));

    let sum_err: f64 = scratch.errs[..trimmed_count].iter().sum();
    let sum_static: f64 = scratch.static_errs[..trimmed_count].iter().sum();

    FineStats {
        trimmed_score: sum_err / trimmed_count as f64,
        static_score: sum_static / trimmed_count as f64,
        inlier_ratio: inliers as f64 / n as f64,
        textured_inliers,
        textured_total,
    }
}

fn select_cut_y(
    prev: &FrameSignatureRef<'_>,
    curr: &FrameSignatureRef<'_>,
    active_top: usize,
    active_bottom: usize,
    shift: usize,
) -> usize {
    let min_y = active_top + shift;
    if active_bottom <= min_y {
        return active_bottom;
    }
    let len = active_bottom - min_y;
    let mut row_err = Vec::with_capacity(len);
    for i in 0..len {
        let y = min_y + i;
        row_err.push(row_diff(prev, y, curr, y - shift, 1));
    }

    let bottom_search_bound = find_clean_cutoff_above_bottom_occlusion(&row_err);

    if let Some(tight) = find_lowest_clean_band(&row_err, min_y, bottom_search_bound, 8.0) {
        return tight;
    }
    if let Some(tight_full) = find_lowest_clean_band(&row_err, min_y, len, 8.0) {
        return tight_full;
    }
    if let Some(relaxed) = find_lowest_clean_band(&row_err, min_y, len, 12.0) {
        return relaxed;
    }

    let win = len.min(9);
    let mut sum: f64 = row_err[(len - win)..len].iter().sum();
    let mut best_avg = sum / win as f64;
    let mut best_idx = len - win / 2 - 1;
    for end in (win..len).rev() {
        sum += row_err[end - win] - row_err[end];
        let avg = sum / win as f64;
        if avg < best_avg {
            best_avg = avg;
            best_idx = end - win / 2 - 1;
        }
    }
    (min_y + best_idx).clamp(min_y, active_bottom)
}

fn find_clean_cutoff_above_bottom_occlusion(row_err: &[f64]) -> usize {
    let len = row_err.len();
    let scan_limit = len.saturating_sub(320);
    let mut dirty_run = 0usize;
    let mut dirty_start: Option<usize> = None;

    for i in (scan_limit..len).rev() {
        if row_err[i] > INLIER_ERR_TOL {
            dirty_run += 1;
            dirty_start = Some(i);
        } else {
            if dirty_run >= 15 {
                if let Some(start) = dirty_start {
                    return start;
                }
            }
            dirty_run = 0;
            dirty_start = None;
        }
    }
    len
}

fn find_lowest_clean_band(
    row_err: &[f64],
    min_y: usize,
    end_exclusive: usize,
    tol: f64,
) -> Option<usize> {
    if end_exclusive < MIN_BAND_ROWS {
        return None;
    }
    let mut run_end: Option<usize> = None;
    let mut run_len = 0usize;
    for i in (0..end_exclusive).rev() {
        if row_err[i] <= tol {
            let re = *run_end.get_or_insert(i);
            run_len += 1;
            if run_len >= MIN_BAND_ROWS {
                let mut band_start = i;
                while band_start > 0 && row_err[band_start - 1] <= tol && (re - band_start) < 40 {
                    band_start -= 1;
                }
                let chosen = (band_start + re * 2) / 3;
                return Some(min_y + chosen + 1);
            }
        } else {
            run_end = None;
            run_len = 0;
        }
    }
    None
}

fn detect_scrolled_up(
    prev: &FrameSignatureRef<'_>,
    curr: &FrameSignatureRef<'_>,
    active_top: usize,
    active_bottom: usize,
    scratch: &mut ScratchBuffers,
) -> bool {
    let active_h = active_bottom.saturating_sub(active_top);
    let max_up = (active_h / 2).min(800);
    if max_up < MIN_SCROLL {
        return false;
    }

    let mut coarse = Vec::with_capacity((max_up - MIN_SCROLL) / COARSE_STEP + 2);
    let mut abs_d = MIN_SCROLL;
    while abs_d <= max_up {
        let overlap_h = active_h - abs_d;
        if overlap_h < 120 {
            break;
        }
        let stride = (overlap_h / 28).max(1);
        let mut sum = 0.0;
        let mut count = 0usize;
        let mut y = active_top;
        while y < active_bottom - abs_d {
            sum += row_diff(prev, y, curr, y + abs_d, 4).min(TRUNC_ERR_CAP);
            count += 1;
            y += stride;
        }
        if count > 0 {
            coarse.push((abs_d, sum / count as f64));
        }
        abs_d += COARSE_STEP;
    }
    coarse.sort_by(|a, b| a.1.total_cmp(&b.1));

    let mut seeds: Vec<usize> = Vec::with_capacity(3);
    for &(s, _) in &coarse {
        if seeds.iter().all(|&existing| existing.abs_diff(s) >= MIN_SEPARATION_PX) {
            seeds.push(s);
            if seeds.len() == 3 {
                break;
            }
        }
    }

    let mut best_trimmed = f64::MAX;
    let mut best_inlier = 0.0;
    let mut best_tex_ok = false;
    let mut best_static = 0.0;
    let mut best_shift = 0usize;
    let mut seen = vec![false; max_up + 1];
    let mut refined: Vec<(usize, f64)> = Vec::with_capacity(seeds.len() * (2 * FINE_RADIUS + 1));

    for &seed in &seeds {
        let lo = seed.saturating_sub(FINE_RADIUS).max(MIN_SCROLL);
        let hi = (seed + FINE_RADIUS).min(max_up);
        for s in lo..=hi {
            if seen[s] || active_h - s < 120 {
                continue;
            }
            seen[s] = true;
            let stats = evaluate_overlap(prev, curr, active_top, active_bottom - s, s as isize, scratch);
            let texture_ok = if stats.textured_total >= 6 {
                stats.textured_inliers >= 5 && stats.textured_inlier_ratio() >= 0.55
            } else {
                stats.trimmed_score <= 3.0 && stats.inlier_ratio >= 0.85
            };
            refined.push((s, stats.trimmed_score));
            if stats.trimmed_score < best_trimmed {
                best_trimmed = stats.trimmed_score;
                best_inlier = stats.inlier_ratio;
                best_tex_ok = texture_ok;
                best_static = stats.static_score;
                best_shift = s;
            }
        }
    }

    if best_shift == 0 {
        return false;
    }
    let second_best = refined
        .iter()
        .filter(|&&(s, _)| s.abs_diff(best_shift) > MIN_SEPARATION_PX)
        .map(|&(_, v)| v)
        .fold(f64::MAX, f64::min);
    let unique_ok = (second_best - best_trimmed >= 2.0) || (best_inlier >= 0.90 && best_trimmed <= 2.5);
    best_trimmed <= 5.5
        && best_inlier >= 0.75
        && best_tex_ok
        && (best_static - best_trimmed >= 2.5)
        && unique_ok
}

fn check_static_fallback(
    prev: &FrameSignatureRef<'_>,
    curr: &FrameSignatureRef<'_>,
    top: usize,
    bottom: usize,
) -> MatchOutcome {
    if is_mostly_static(prev, curr, top, bottom) {
        MatchOutcome::Static
    } else {
        MatchOutcome::NoMatchMoved
    }
}

fn has_micro_shift_static(
    prev: &FrameSignatureRef<'_>,
    curr: &FrameSignatureRef<'_>,
    active_top: usize,
    active_bottom: usize,
    scratch: &mut ScratchBuffers,
) -> bool {
    let active_h = active_bottom.saturating_sub(active_top);
    if active_h < MIN_AVAILABLE_HEIGHT {
        return false;
    }
    let limit = (MIN_SCROLL as isize) - 1;
    for d in -limit..=limit {
        if d == 0 {
            continue;
        }
        let (y_start, y_end) = if d > 0 {
            (active_top + d as usize, active_bottom)
        } else {
            (active_top, (active_bottom as isize + d).max(0) as usize)
        };
        if y_end <= y_start || (y_end - y_start) < 120 {
            continue;
        }
        scratch.errs.clear();
        let mut inliers = 0usize;
        let mut y = y_start;
        while y < y_end {
            let curr_y = (y as isize - d) as usize;
            let e = row_diff(prev, y, curr, curr_y, 2);
            scratch.errs.push(e);
            if e <= INLIER_ERR_TOL {
                inliers += 1;
            }
            y += 4;
        }
        let n = scratch.errs.len();
        if n == 0 {
            continue;
        }
        let trimmed_count = ((n as f64) * 0.85).floor().max(1.0) as usize;
        let nth = trimmed_count - 1;
        scratch.errs.select_nth_unstable_by(nth, |a, b| a.total_cmp(b));
        let sum: f64 = scratch.errs[..trimmed_count].iter().sum();
        let trimmed = sum / trimmed_count as f64;
        let inlier_ratio = inliers as f64 / n as f64;
        if trimmed <= 5.5 && inlier_ratio >= 0.78 {
            return true;
        }
    }
    false
}

fn is_mostly_static(
    prev: &FrameSignatureRef<'_>,
    curr: &FrameSignatureRef<'_>,
    top: usize,
    bottom: usize,
) -> bool {
    let mut total = 0usize;
    let mut clean = 0usize;
    let mut y = top;
    while y < bottom {
        if row_diff(prev, y, curr, y, 2) <= 3.0 {
            clean += 1;
        }
        total += 1;
        y += 4;
    }
    total > 0 && (clean as f64 / total as f64) >= 0.88
}

fn range_diff(
    prev: &FrameSignatureRef<'_>,
    curr: &FrameSignatureRef<'_>,
    top: usize,
    bottom: usize,
    row_stride: usize,
    col_stride: usize,
) -> f64 {
    let mut sum = 0.0;
    let mut count = 0usize;
    let mut y = top;
    while y < bottom {
        sum += row_diff(prev, y, curr, y, col_stride);
        count += 1;
        y += row_stride;
    }
    if count > 0 {
        sum / count as f64
    } else {
        f64::MAX
    }
}

#[inline]
pub fn row_diff(
    a: &FrameSignatureRef<'_>,
    ay: usize,
    b: &FrameSignatureRef<'_>,
    by: usize,
    col_stride: usize,
) -> f64 {
    let cols = a.cols;
    let row_bytes = cols * 3;
    let a_row = &a.rgb[ay * row_bytes..(ay + 1) * row_bytes];
    let b_row = &b.rgb[by * row_bytes..(by + 1) * row_bytes];

    if col_stride <= 1 {
        let mut sum: u32 = 0;
        let a_chunks = a_row.chunks_exact(16);
        let b_chunks = b_row.chunks_exact(16);
        let a_rem = a_chunks.remainder();
        let b_rem = b_chunks.remainder();
        for (ac, bc) in a_chunks.zip(b_chunks) {
            let mut lane_sum = 0u32;
            for i in 0..16 {
                lane_sum += ac[i].abs_diff(bc[i]) as u32;
            }
            sum += lane_sum;
        }
        for (&x, &y) in a_rem.iter().zip(b_rem.iter()) {
            sum += x.abs_diff(y) as u32;
        }
        return sum as f64 / row_bytes as f64;
    }

    let mut sum: u32 = 0;
    let mut count: usize = 0;
    for (ac, bc) in a_row
        .chunks_exact(3)
        .step_by(col_stride)
        .zip(b_row.chunks_exact(3).step_by(col_stride))
    {
        sum += ac[0].abs_diff(bc[0]) as u32
            + ac[1].abs_diff(bc[1]) as u32
            + ac[2].abs_diff(bc[2]) as u32;
        count += 3;
    }
    if count > 0 {
        sum as f64 / count as f64
    } else {
        0.0
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::Instant;

    const FRAME_H: usize = 2400;

    struct OwnedSignature {
        height: usize,
        cols: usize,
        rgb: Vec<u8>,
        row_energy: Vec<i32>,
    }

    impl OwnedSignature {
        fn as_ref(&self) -> FrameSignatureRef<'_> {
            FrameSignatureRef {
                height: self.height,
                cols: self.cols,
                rgb: &self.rgb,
                row_energy: &self.row_energy,
            }
        }
    }

    fn make_rich_world(world_h: usize) -> Vec<Vec<u8>> {
        let cols = DEFAULT_COLS;
        (0..world_h)
            .map(|y| {
                let mut row = vec![0u8; cols * 3];
                let card = y / 180;
                let in_card = y % 180;
                let is_divider = in_card < 4;
                let is_title = (20..=42).contains(&in_card);
                let is_body1 = (60..=76).contains(&in_card);
                let is_body2 = (92..=108).contains(&in_card);
                let is_badge = (126..=148).contains(&in_card);

                for c in 0..cols {
                    let mut r: u8 = 245;
                    let mut g: u8 = 246;
                    let mut b: u8 = 250;
                    if is_divider {
                        r = 210;
                        g = 215;
                        b = 222;
                    } else if is_title && (10..=(50 + (card * 17) % 45)).contains(&c) {
                        let bit = ((c * 7 + card * 31 + y * 3) % 5) != 0;
                        if bit {
                            r = (30 + (card * 47) % 90) as u8;
                            g = (40 + (card * 29) % 80) as u8;
                            b = (120 + (card * 61) % 110) as u8;
                        }
                    } else if (is_body1 || is_body2) && (10..=110).contains(&c) {
                        let hash = (c * 13 + y * 7 + card * 53) & 7;
                        if hash < 4 {
                            r = 65;
                            g = 75;
                            b = 88;
                        }
                    } else if is_badge && (12..=28).contains(&c) {
                        r = (60 + (card * 73) % 170) as u8;
                        g = (180 - (card * 37) % 110) as u8;
                        b = (90 + (card * 97) % 140) as u8;
                    }
                    row[c * 3] = r;
                    row[c * 3 + 1] = g;
                    row[c * 3 + 2] = b;
                }
                row
            })
            .collect()
    }

    fn build_frame(
        world: &[Vec<u8>],
        scroll_y: usize,
        top_bar_h: usize,
        bottom_bar_h: usize,
        scrollbar: bool,
        fab: bool,
        white_after_world_y: Option<usize>,
    ) -> OwnedSignature {
        let cols = DEFAULT_COLS;
        let mut rgb = vec![0u8; FRAME_H * cols * 3];
        let mut row_energy = vec![0i32; FRAME_H];

        for y in 0..FRAME_H {
            let wy = scroll_y + y;
            let mut base_row = if y < top_bar_h {
                (0..cols * 3)
                    .map(|idx| {
                        let c = idx / 3;
                        let ch = idx % 3;
                        if y > top_bar_h.saturating_sub(3) {
                            180
                        } else if (40..=64).contains(&y) && (14..=54).contains(&c) && ((c + y) % 3 != 0) {
                            if ch == 2 { 220 } else { 40 }
                        } else if ch == 0 {
                            24
                        } else if ch == 1 {
                            32
                        } else {
                            44
                        }
                    })
                    .collect::<Vec<u8>>()
            } else if y >= FRAME_H - bottom_bar_h {
                (0..cols * 3)
                    .map(|idx| {
                        let c = idx / 3;
                        let ch = idx % 3;
                        let mid = FRAME_H - bottom_bar_h / 2;
                        if y < FRAME_H - bottom_bar_h + 3 {
                            190
                        } else if (10..=15).contains(&(c % 25))
                            && (mid.saturating_sub(12)..=mid + 12).contains(&y)
                        {
                            if ch == 1 { 200 } else { 80 }
                        } else {
                            30
                        }
                    })
                    .collect::<Vec<u8>>()
            } else if white_after_world_y.is_some_and(|w| wy >= w) {
                vec![255u8; cols * 3]
            } else {
                world[wy.min(world.len() - 1)].clone()
            };

            if scrollbar && ((top_bar_h + 120)..=(top_bar_h + 380)).contains(&y) {
                for c in (cols - 2)..cols {
                    base_row[c * 3] = 120;
                    base_row[c * 3 + 1] = 130;
                    base_row[c * 3 + 2] = 140;
                }
            }

            if fab {
                let f_lo = (FRAME_H - bottom_bar_h).saturating_sub(220);
                let f_hi = (FRAME_H - bottom_bar_h).saturating_sub(60);
                if (f_lo..=f_hi).contains(&y) {
                    for c in (cols - 18)..(cols - 4) {
                        base_row[c * 3] = 0;
                        base_row[c * 3 + 1] = 200;
                        base_row[c * 3 + 2] = 220;
                    }
                }
            }

            let out_base = y * cols * 3;
            rgb[out_base..out_base + cols * 3].copy_from_slice(&base_row);

            let mut energy: i32 = 0;
            for c in 1..cols {
                energy += (base_row[c * 3].abs_diff(base_row[(c - 1) * 3]) as i32
                    + base_row[c * 3 + 1].abs_diff(base_row[(c - 1) * 3 + 1]) as i32
                    + base_row[c * 3 + 2].abs_diff(base_row[(c - 1) * 3 + 2]) as i32)
                    / 3;
            }
            row_energy[y] = energy / (cols as i32 - 1);
        }

        OwnedSignature {
            height: FRAME_H,
            cols,
            rgb,
            row_energy,
        }
    }

    #[test]
    fn plain_scroll_small_medium_large_deltas() {
        let world = make_rich_world(8000);
        let f0 = build_frame(&world, 0, 0, 0, false, false, None);
        for delta in [320usize, 880, 1560] {
            let f1 = build_frame(&world, delta, 0, 0, false, false, None);
            match match_frames(&f0.as_ref(), &f1.as_ref(), 100, 2200) {
                MatchOutcome::Matched { delta_y, .. } => {
                    assert!(delta_y.abs_diff(delta) <= 1, "delta_y={delta_y} expected ~{delta}");
                }
                other => panic!("Expected Matched for delta={delta}, got {other:?}"),
            }
        }
    }

    #[test]
    fn fixed_top_header_excluded_from_overlap() {
        let world = make_rich_world(8000);
        let header_h = ((FRAME_H as f64) * 0.16) as usize;
        let delta = 740usize;
        let f0 = build_frame(&world, 0, header_h, 0, false, false, None);
        let f1 = build_frame(&world, delta, header_h, 0, false, false, None);
        match match_frames(&f0.as_ref(), &f1.as_ref(), 100, 2200) {
            MatchOutcome::Matched { delta_y, cut_y, .. } => {
                assert!(delta_y.abs_diff(delta) <= 1);
                assert!(cut_y - delta_y >= header_h);
            }
            other => panic!("Expected Matched, got {other:?}"),
        }
    }

    #[test]
    fn fixed_bottom_bar_excluded_and_clean_cut() {
        let world = make_rich_world(8000);
        let bottom_h = ((FRAME_H as f64) * 0.14) as usize;
        let delta = 650usize;
        let f0 = build_frame(&world, 0, 0, bottom_h, false, false, None);
        let f1 = build_frame(&world, delta, 0, bottom_h, false, false, None);
        match match_frames(&f0.as_ref(), &f1.as_ref(), 100, 2250) {
            MatchOutcome::Matched { delta_y, cut_y, .. } => {
                assert!(delta_y.abs_diff(delta) <= 1);
                assert!(cut_y <= FRAME_H - bottom_h);
            }
            other => panic!("Expected Matched, got {other:?}"),
        }
    }

    #[test]
    fn header_footer_scrollbar_and_fab_handled() {
        let world = make_rich_world(8000);
        let header_h = 320usize;
        let footer_h = 260usize;
        let delta = 720usize;
        let f0 = build_frame(&world, 0, header_h, footer_h, true, true, None);
        let f1 = build_frame(&world, delta, header_h, footer_h, true, true, None);
        match match_frames(&f0.as_ref(), &f1.as_ref(), 90, 2260) {
            MatchOutcome::Matched { delta_y, cut_y, .. } => {
                assert!(delta_y.abs_diff(delta) <= 1);
                assert!(cut_y <= FRAME_H - footer_h - 220 + 20);
            }
            other => panic!("Expected Matched, got {other:?}"),
        }
    }

    #[test]
    fn solid_white_bottom_does_not_drop_content() {
        let world = make_rich_world(4000);
        let delta = 420usize;
        let f0 = build_frame(&world, 0, 0, 0, false, false, Some(1600));
        let f1 = build_frame(&world, delta, 0, 0, false, false, Some(1600));
        match match_frames(&f0.as_ref(), &f1.as_ref(), 100, 2200) {
            MatchOutcome::Matched { delta_y, .. } => assert!(delta_y.abs_diff(delta) <= 1),
            other => panic!("Expected Matched, got {other:?}"),
        }
    }

    #[test]
    fn repetitive_chat_bubbles_with_distinct_text_match_uniquely() {
        let cols = DEFAULT_COLS;
        let world: Vec<Vec<u8>> = (0..7000)
            .map(|y| {
                let msg_idx = y / 150;
                let in_msg = y % 150;
                let is_left = msg_idx % 2 == 0;
                let mut row = vec![0u8; cols * 3];
                for c in 0..cols {
                    let mut r = 236u8;
                    let mut g = 238u8;
                    let mut b = 242u8;
                    let b_start = if is_left { 16 } else { 44 };
                    let b_end = if is_left { 86 } else { 114 };
                    if (16..=132).contains(&in_msg) && (b_start..=b_end).contains(&c) {
                        r = if is_left { 255 } else { 185 };
                        g = if is_left { 255 } else { 240 };
                        b = if is_left { 255 } else { 195 };
                        if (42..=96).contains(&in_msg) && ((b_start + 8)..=(b_end - 10)).contains(&c) {
                            let pat = (c * 11 + msg_idx * 43 + in_msg * 5) % 9;
                            if pat < 3 {
                                r = (35 + (msg_idx * 19) % 40) as u8;
                                g = 40;
                                b = 50;
                            }
                        }
                    }
                    let av_range = if is_left { 4..=12 } else { 116..=124 };
                    if (20..=52).contains(&in_msg) && av_range.contains(&c) {
                        r = (40 + (msg_idx * 67) % 190) as u8;
                        g = (50 + (msg_idx * 41) % 180) as u8;
                        b = (60 + (msg_idx * 83) % 180) as u8;
                    }
                    row[c * 3] = r;
                    row[c * 3 + 1] = g;
                    row[c * 3 + 2] = b;
                }
                row
            })
            .collect();

        let delta = 600usize;
        let f0 = build_frame(&world, 0, 0, 0, false, false, None);
        let f1 = build_frame(&world, delta, 0, 0, false, false, None);
        match match_frames(&f0.as_ref(), &f1.as_ref(), 100, 2200) {
            MatchOutcome::Matched { delta_y, .. } => assert!(delta_y.abs_diff(delta) <= 1),
            other => panic!("Expected Matched, got {other:?}"),
        }
    }

    #[test]
    fn static_frames_detected_as_static() {
        let world = make_rich_world(4000);
        let f0 = build_frame(&world, 200, 0, 0, false, false, None);
        let f1 = build_frame(&world, 200, 0, 0, false, false, None);
        assert_eq!(match_frames(&f0.as_ref(), &f1.as_ref(), 100, 2200), MatchOutcome::Static);

        let f_bounce = build_frame(&world, 198, 0, 0, false, false, None);
        assert_eq!(match_frames(&f0.as_ref(), &f_bounce.as_ref(), 100, 2200), MatchOutcome::Static);
    }

    #[test]
    fn upward_scroll_detected_as_scrolled_up() {
        let world = make_rich_world(4000);
        let f0 = build_frame(&world, 600, 0, 0, false, false, None);
        let f1 = build_frame(&world, 400, 0, 0, false, false, None);
        assert_eq!(match_frames(&f0.as_ref(), &f1.as_ref(), 100, 2200), MatchOutcome::ScrolledUp);
    }

    #[test]
    fn unrelated_or_huge_jump_detected_as_no_match() {
        let world = make_rich_world(8000);
        let f0 = build_frame(&world, 0, 0, 0, false, false, None);
        let f1 = build_frame(&world, 2300, 0, 0, false, false, None);
        assert_eq!(match_frames(&f0.as_ref(), &f1.as_ref(), 100, 2200), MatchOutcome::NoMatchMoved);
    }

    #[test]
    fn dynamic_bottom_bar_height_adapts_cleanly() {
        let world = make_rich_world(8000);
        let delta = 580usize;
        let f0 = build_frame(&world, 0, 0, 340, false, false, None);
        let f1 = build_frame(&world, delta, 0, 220, false, false, None);
        match match_frames(&f0.as_ref(), &f1.as_ref(), 100, 2250) {
            MatchOutcome::Matched { delta_y, cut_y, .. } => {
                assert!(delta_y.abs_diff(delta) <= 1);
                assert!(cut_y <= FRAME_H - 340);
            }
            other => panic!("Expected Matched (shrink), got {other:?}"),
        }

        let f2 = build_frame(&world, delta * 2, 0, 340, false, false, None);
        match match_frames(&f1.as_ref(), &f2.as_ref(), 100, 2250) {
            MatchOutcome::Matched { delta_y, cut_y, .. } => {
                assert!(delta_y.abs_diff(delta) <= 1);
                assert!(cut_y <= FRAME_H - 220);
            }
            other => panic!("Expected Matched (grow), got {other:?}"),
        }
    }

    #[test]
    fn top_docked_overlay_excluded_cleanly() {
        let world = make_rich_world(8000);
        let delta = 520usize;
        let top_overlay = 280usize;
        let f0 = build_frame(&world, 0, 0, 0, false, false, None);
        let f1 = build_frame(&world, delta, top_overlay, 0, false, false, None);
        match match_frames(&f0.as_ref(), &f1.as_ref(), top_overlay, 2320) {
            MatchOutcome::Matched { delta_y, cut_y, .. } => {
                assert!(delta_y.abs_diff(delta) <= 1);
                assert!(cut_y - delta_y >= top_overlay);
            }
            other => panic!("Expected Matched, got {other:?}"),
        }
    }

    #[test]
    fn extract_signature_matches_reference_formula_and_padded_stride() {
        let width = 320usize;
        let height = 16usize;
        let cols = DEFAULT_COLS;
        let stride = width * 4 + 64; // padded row stride
        let mut pixels = vec![0u8; (height - 1) * stride + width * 4];
        for y in 0..height {
            for x in 0..width {
                let p = y * stride + x * 4;
                pixels[p] = ((x * 3 + y * 5) & 0xFF) as u8;
                pixels[p + 1] = ((x * 7 + y * 11) & 0xFF) as u8;
                pixels[p + 2] = ((x * 13 + y * 17) & 0xFF) as u8;
                pixels[p + 3] = 255;
            }
        }
        let mut out_rgb = vec![0u8; height * cols * 3];
        let mut out_energy = vec![0i32; height];
        assert!(extract_signature_from_rgba(
            &pixels,
            width,
            height,
            stride,
            cols,
            &mut out_rgb,
            &mut out_energy,
        ));

        let margin_x = ((width as f32 * 0.04 + 0.5).floor() as usize).clamp(0, width / 4);
        let usable_w = (width - 2 * margin_x).max(1);
        for c in 0..cols {
            let x = (margin_x + (c * (usable_w - 1)) / (cols - 1)).min(width - 1);
            let y = 7usize;
            let p = y * stride + x * 4;
            let dst = (y * cols + c) * 3;
            assert_eq!(out_rgb[dst], pixels[p]);
            assert_eq!(out_rgb[dst + 1], pixels[p + 1]);
            assert_eq!(out_rgb[dst + 2], pixels[p + 2]);
        }
        assert!(out_energy[7] > 0);
    }

    #[test]
    fn bench_match_latency_smoke() {
        let world = make_rich_world(8000);
        let f0 = build_frame(&world, 0, 280, 240, true, false, None);
        let f1 = build_frame(&world, 720, 280, 240, true, false, None);
        let t0 = Instant::now();
        let iters = 20;
        for _ in 0..iters {
            let out = match_frames(&f0.as_ref(), &f1.as_ref(), 90, 2260);
            assert!(matches!(out, MatchOutcome::Matched { .. }));
        }
        let per_iter_us = t0.elapsed().as_micros() / iters;
        eprintln!("Rust match_frames avg: {per_iter_us} us/frame");
    }
}
