//! The app's existing small Markdown dialect, batched for settled cold documents only.
use crate::{STATUS_OK, STATUS_PANIC, STATUS_REQUEST_ERROR, SearchBuffer, check_cancelled, task};
use std::borrow::Cow;
use std::collections::{BTreeMap, HashSet};
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::ptr;
use std::slice;
use std::sync::atomic::AtomicBool;
#[cfg(feature = "rust-app")]
use std::sync::atomic::Ordering;

const MAGIC: u32 = 0x314d_5853;
const COMPATIBILITY: i32 = 4;
const MAX_REQUEST: usize = 4 * 1024 * 1024;
const MAX_RESPONSE: usize = 16 * 1024 * 1024;
const MAX_BATCH_DOCUMENTS: usize = 16;
const MAX_DOCUMENT_RESPONSE: usize = MAX_RESPONSE - 8 - 8 * MAX_BATCH_DOCUMENTS;
const MAX_DOCUMENT: usize = 512 * 1024;
const MAX_NODES: usize = 50_000;
const POLL: usize = 8192;

/// # Safety
/// Request bytes remain readable and output remains writable throughout this synchronous call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_markdown_parse(
    id: u64,
    request: *const u8,
    len: usize,
    output: *mut SearchBuffer,
) -> i32 {
    if output.is_null() {
        return STATUS_REQUEST_ERROR;
    }
    unsafe {
        output.write(SearchBuffer {
            data: ptr::null_mut(),
            len: 0,
        })
    };
    if request.is_null() || !(8..=MAX_REQUEST).contains(&len) {
        return STATUS_REQUEST_ERROR;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let cancelled = task(id).ok_or(STATUS_REQUEST_ERROR)?;
        check_cancelled(&cancelled)?;
        // SAFETY: JNI retains this request until the synchronous call exits.
        let bytes = unsafe { slice::from_raw_parts(request, len) };
        let mut input = crate::Input { bytes, at: 0 };
        if input.u32() != Some(MAGIC) {
            return Err(STATUS_REQUEST_ERROR);
        }
        let count = input.u32().ok_or(STATUS_REQUEST_ERROR)? as usize;
        if !(1..=MAX_BATCH_DOCUMENTS).contains(&count) {
            return Err(STATUS_REQUEST_ERROR);
        }
        let mut response = Writer::with_capacity(MAX_RESPONSE, len + len / 2 + 64);
        response.u32(MAGIC)?;
        response.u32(count as u32)?;
        for index in 0..count {
            check_cancelled(&cancelled)?;
            let text = input.string().ok_or(STATUS_REQUEST_ERROR)?;
            append_document(&mut response, text, count - index - 1, &cancelled)?;
        }
        if input.at != bytes.len() {
            return Err(STATUS_REQUEST_ERROR);
        }
        check_cancelled(&cancelled)?;
        let owned = response.bytes.into_boxed_slice();
        let len = owned.len();
        let data = Box::into_raw(owned) as *mut u8;
        unsafe { output.write(SearchBuffer { data, len }) };
        Ok(())
    }));
    match result {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

fn append_document(
    writer: &mut Writer,
    text: &str,
    remaining_documents: usize,
    cancelled: &AtomicBool,
) -> Result<(), i32> {
    if text.len() > MAX_DOCUMENT {
        return writer.u32(COMPATIBILITY as u32);
    }
    let start = writer.bytes.len();
    let batch_limit = writer.limit;
    // Later documents must always have room for at least their fallback status.
    writer.limit = (batch_limit - 4 * remaining_documents).min(start + 8 + MAX_DOCUMENT_RESPONSE);
    let result = (|| {
        writer.u32(0)?;
        writer.u32(0)?;
        write_document(writer, text, cancelled)
    })();
    writer.limit = batch_limit;
    match result {
        Ok(()) => {
            let length = (writer.bytes.len() - start - 8) as u32;
            writer.bytes[start + 4..start + 8].copy_from_slice(&length.to_le_bytes());
            Ok(())
        }
        Err(COMPATIBILITY) => {
            writer.bytes.truncate(start);
            writer.u32(COMPATIBILITY as u32)
        }
        Err(status) => Err(status),
    }
}

struct Writer {
    bytes: Vec<u8>,
    limit: usize,
}
impl Writer {
    fn new(limit: usize) -> Self {
        Self::with_capacity(limit, 0)
    }
    fn with_capacity(limit: usize, capacity: usize) -> Self {
        Self {
            bytes: Vec::with_capacity(capacity.min(limit)),
            limit,
        }
    }
    fn extend(&mut self, value: &[u8]) -> Result<(), i32> {
        if self
            .bytes
            .len()
            .checked_add(value.len())
            .is_none_or(|n| n > self.limit)
        {
            return Err(COMPATIBILITY);
        }
        self.bytes.extend_from_slice(value);
        Ok(())
    }
    fn u32(&mut self, value: u32) -> Result<(), i32> {
        self.extend(&value.to_le_bytes())
    }
    fn string(&mut self, value: &str) -> Result<(), i32> {
        self.u32(value.len() as u32)?;
        self.extend(value.as_bytes())
    }
}

#[cfg_attr(feature = "rust-app", derive(Clone, Debug, PartialEq, Eq))]
pub enum Block {
    Heading(u32, String),
    Paragraph(String),
    Bullet(Bullet),
    Code(String, String),
    Quote(String),
    Rule,
    Table(Vec<String>, Vec<Vec<String>>),
}
#[cfg_attr(feature = "rust-app", derive(Clone, Debug, PartialEq, Eq))]
pub struct Bullet {
    pub items: Vec<String>,
    pub ordered: bool,
    pub depth: u32,
    pub start: u32,
    pub children: BTreeMap<usize, Vec<Bullet>>,
}
/// A complete parse. Inline runs are keyed by their exact block/list/cell source.
#[cfg(feature = "rust-app")]
#[derive(Debug)]
pub struct Document {
    pub blocks: Vec<Block>,
    pub inline: BTreeMap<String, Vec<InlineRun>>,
}

#[cfg(feature = "rust-app")]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ParseError {
    Cancelled,
    Unsupported,
    Budget,
    Failed,
}

/// Callers may lower the native ceilings; raising them never disables a ceiling.
#[cfg(feature = "rust-app")]
#[derive(Clone, Copy, Debug)]
pub struct ParseLimits {
    pub source_bytes: usize,
    pub nodes: usize,
    pub output_bytes: usize,
    pub list_depth: u32,
    pub inline_bytes: usize,
}

#[cfg(feature = "rust-app")]
impl Default for ParseLimits {
    fn default() -> Self {
        Self {
            source_bytes: MAX_DOCUMENT,
            nodes: MAX_NODES,
            output_bytes: MAX_RESPONSE,
            list_depth: 32,
            inline_bytes: MAX_DOCUMENT,
        }
    }
}

/// Parse without JNI/task ownership. Failure never supplies a partial document.
#[cfg(feature = "rust-app")]
pub fn parse(text: &str, cancelled: &AtomicBool) -> Result<Document, ParseError> {
    parse_with_limits(text, cancelled, ParseLimits::default())
}

/// Incremental renderers use exactly the same fence dialect as the block parser.
#[cfg(feature = "rust-app")]
pub fn is_fence_start(line: &str) -> bool {
    fence(trim(line)).is_some()
}

#[cfg(feature = "rust-app")]
pub fn is_fence_end(line: &str) -> bool {
    fence_close(line)
}

#[cfg(feature = "rust-app")]
pub fn parse_with_limits(
    text: &str,
    cancelled: &AtomicBool,
    limits: ParseLimits,
) -> Result<Document, ParseError> {
    match catch_unwind(AssertUnwindSafe(|| parse_typed(text, cancelled, limits))) {
        Ok(result) => result,
        Err(_) => Err(ParseError::Failed),
    }
}

#[cfg(feature = "rust-app")]
fn typed_cancel(cancelled: &AtomicBool) -> Result<(), ParseError> {
    if cancelled.load(Ordering::Relaxed) {
        Err(ParseError::Cancelled)
    } else {
        Ok(())
    }
}

#[cfg(feature = "rust-app")]
fn typed_status(status: i32, cancelled: &AtomicBool) -> ParseError {
    if cancelled.load(Ordering::Relaxed) {
        ParseError::Cancelled
    } else if status == COMPATIBILITY {
        ParseError::Budget
    } else {
        ParseError::Failed
    }
}

#[cfg(feature = "rust-app")]
struct TypedBudget {
    nodes: usize,
    bytes: usize,
    max_nodes: usize,
    max_bytes: usize,
}

#[cfg(feature = "rust-app")]
impl TypedBudget {
    fn add(&mut self, nodes: usize, bytes: usize) -> Result<(), ParseError> {
        self.nodes = self.nodes.checked_add(nodes).ok_or(ParseError::Budget)?;
        self.bytes = self.bytes.checked_add(bytes).ok_or(ParseError::Budget)?;
        if self.nodes > self.max_nodes || self.bytes > self.max_bytes {
            return Err(ParseError::Budget);
        }
        Ok(())
    }
}

#[cfg(feature = "rust-app")]
fn parse_typed(
    text: &str,
    cancelled: &AtomicBool,
    limits: ParseLimits,
) -> Result<Document, ParseError> {
    typed_cancel(cancelled)?;
    if text.len() > limits.source_bytes.min(MAX_DOCUMENT) {
        return Err(ParseError::Budget);
    }
    // Preflight lines/depth before allocating a block tree or entering list recursion.
    let max_nodes = limits.nodes.min(MAX_NODES);
    let mut line_count = 0usize;
    for line in text.split(['\r', '\n']) {
        typed_cancel(cancelled)?;
        line_count += 1;
        if line_count > max_nodes {
            return Err(ParseError::Budget);
        }
        if list_marker(line).is_some_and(|marker| marker.depth > limits.list_depth.min(32)) {
            return Err(ParseError::Budget);
        }
        for (index, ch) in line.char_indices() {
            if index % POLL == 0 {
                typed_cancel(cancelled)?;
            }
            if (!ch.is_ascii() && (crate::java_whitespace(ch) || ch.is_numeric()))
                || matches!(ch, '\u{0085}' | '\u{2028}' | '\u{2029}')
            {
                return Err(ParseError::Unsupported);
            }
        }
    }
    let normalized = normalize_line_endings(text);
    let blocks =
        parse_blocks(&normalized, cancelled).map_err(|status| typed_status(status, cancelled))?;
    let mut budget = TypedBudget {
        nodes: 0,
        bytes: 0,
        max_nodes,
        max_bytes: limits.output_bytes.min(MAX_RESPONSE),
    };
    let mut inline = BTreeMap::new();
    for block in &blocks {
        typed_cancel(cancelled)?;
        budget.add(1, std::mem::size_of::<Block>())?;
        match block {
            Block::Heading(_, text) | Block::Paragraph(text) | Block::Quote(text) => {
                typed_leaf(text, &mut inline, &mut budget, cancelled, limits)?;
            }
            Block::Bullet(bullet) => {
                typed_bullet(bullet, &mut inline, &mut budget, cancelled, limits)?;
            }
            Block::Code(language, code) => budget.add(0, language.len() + code.len())?,
            Block::Rule => {}
            Block::Table(header, rows) => {
                budget.add(rows.len(), 0)?;
                for row in std::iter::once(header).chain(rows) {
                    for cell in row {
                        typed_leaf(cell, &mut inline, &mut budget, cancelled, limits)?;
                    }
                }
            }
        }
    }
    typed_cancel(cancelled)?;
    Ok(Document { blocks, inline })
}

#[cfg(feature = "rust-app")]
fn typed_bullet(
    bullet: &Bullet,
    inline: &mut BTreeMap<String, Vec<InlineRun>>,
    budget: &mut TypedBudget,
    cancelled: &AtomicBool,
    limits: ParseLimits,
) -> Result<(), ParseError> {
    typed_cancel(cancelled)?;
    budget.add(1, std::mem::size_of::<Bullet>())?;
    for text in &bullet.items {
        typed_leaf(text, inline, budget, cancelled, limits)?;
    }
    for children in bullet.children.values() {
        for child in children {
            typed_bullet(child, inline, budget, cancelled, limits)?;
        }
    }
    Ok(())
}

#[cfg(feature = "rust-app")]
fn typed_leaf(
    text: &str,
    inline: &mut BTreeMap<String, Vec<InlineRun>>,
    budget: &mut TypedBudget,
    cancelled: &AtomicBool,
    limits: ParseLimits,
) -> Result<(), ParseError> {
    typed_cancel(cancelled)?;
    budget.add(1, text.len())?;
    if inline.contains_key(text)
        || !text
            .bytes()
            .any(|b| matches!(b, b'\\' | b'`' | b'*' | b'_' | b'~' | b'[' | b'/'))
    {
        return Ok(());
    }
    if text.len() > limits.inline_bytes.min(MAX_DOCUMENT) {
        return Err(ParseError::Budget);
    }
    let runs = InlineParser::new(text, cancelled)
        .parse()
        .map_err(|status| typed_status(status, cancelled))?;
    // Include both the exact source map key and all owned inline strings/targets.
    budget.add(0, text.len())?;
    for run in &runs {
        typed_cancel(cancelled)?;
        budget.add(
            1,
            std::mem::size_of::<InlineRun>()
                + run.text.len()
                + run.link.as_ref().map_or(0, String::len),
        )?;
    }
    inline.insert(text.to_owned(), runs);
    Ok(())
}
struct ListMarker<'a> {
    text: &'a str,
    ordered: bool,
    depth: u32,
    start: u32,
}
enum LineKind<'a> {
    Empty,
    Fence(&'a str),
    Heading(u32, &'a str),
    Rule,
    Quote,
    Table,
    List(ListMarker<'a>),
    Paragraph,
}

fn regex_space(byte: u8) -> bool {
    matches!(byte, b' ' | b'\t' | 0x0b | 0x0c)
}
fn trim(text: &str) -> &str {
    text.trim_matches(crate::java_whitespace)
}
fn trim_start(text: &str) -> &str {
    text.trim_start_matches(crate::java_whitespace)
}

fn fence(line: &str) -> Option<&str> {
    let bytes = line.as_bytes();
    let ticks = bytes.iter().take_while(|&&b| b == b'`').count();
    if ticks < 3 {
        return None;
    }
    let mut start = ticks;
    while start < bytes.len() && regex_space(bytes[start]) {
        start += 1;
    }
    if bytes[start..].iter().any(|&b| b == b'`' || regex_space(b)) {
        return None;
    }
    Some(&line[start..])
}
fn fence_close(line: &str) -> bool {
    let value = trim(line);
    value.len() >= 3 && value.bytes().all(|b| b == b'`')
}
fn heading(line: &str) -> Option<(u32, &str)> {
    let bytes = line.as_bytes();
    let count = bytes.iter().take_while(|&&b| b == b'#').count();
    if !(1..=6).contains(&count) || count >= bytes.len() || !regex_space(bytes[count]) {
        return None;
    }
    let mut at = count;
    while at < bytes.len() && regex_space(bytes[at]) {
        at += 1;
    }
    Some((count as u32, trim(&line[at..])))
}
fn rule(line: &str) -> bool {
    let mut marker = None;
    let mut count = 0;
    for b in line.bytes() {
        if regex_space(b) {
            continue;
        }
        if !matches!(b, b'-' | b'*' | b'_') || marker.is_some_and(|m| m != b) {
            return false;
        }
        marker = Some(b);
        count += 1;
    }
    count >= 3
}
fn list_marker(line: &str) -> Option<ListMarker<'_>> {
    let bytes = line.as_bytes();
    let mut at = 0;
    let mut spaces = 0;
    while at < bytes.len() && regex_space(bytes[at]) {
        spaces += if bytes[at] == b'\t' { 2 } else { 1 };
        at += 1;
    }
    let marker_at = at;
    let (ordered, start) = if bytes
        .get(at)
        .is_some_and(|&b| matches!(b, b'-' | b'*' | b'+'))
    {
        at += 1;
        (false, 1)
    } else {
        while at < bytes.len() && bytes[at].is_ascii_digit() {
            at += 1;
        }
        if at == marker_at || !bytes.get(at).is_some_and(|&b| matches!(b, b'.' | b')')) {
            return None;
        }
        let number = line[marker_at..at]
            .parse::<i32>()
            .unwrap_or(1)
            .clamp(0, 9999) as u32;
        at += 1;
        (true, number)
    };
    if !bytes.get(at).is_some_and(|&b| regex_space(b)) {
        return None;
    }
    while at < bytes.len() && regex_space(bytes[at]) {
        at += 1;
    }
    Some(ListMarker {
        text: &line[at..],
        ordered,
        depth: (spaces / 2).min(4),
        start,
    })
}
fn trimmed_table_span(line: &str) -> (&str, usize, usize) {
    let value = trim(line);
    let mut start = 0;
    let mut end = value.len();
    if value.starts_with('|') {
        start += 1;
    }
    if end > start && value.ends_with('|') && !value.ends_with("\\|") {
        end -= 1;
    }
    (value, start, end)
}
fn count_table_columns(line: &str) -> usize {
    let (value, start, end) = trimmed_table_span(line);
    let bytes = value.as_bytes();
    let mut count = 0usize;
    let mut at = start;
    loop {
        if at + 1 < end && bytes[at] == b'\\' && bytes[at + 1] == b'|' {
            at += 2;
            continue;
        }
        if at == end || bytes[at] == b'|' {
            count += 1;
            if at == end {
                break;
            }
        }
        at += 1;
    }
    count
}
fn valid_separator_columns(separator: &str) -> Option<usize> {
    let (value, start, end) = trimmed_table_span(separator);
    let bytes = value.as_bytes();
    let mut count = 0usize;
    let mut cell_start = start;
    let mut at = start;
    loop {
        if at + 1 < end && bytes[at] == b'\\' && bytes[at + 1] == b'|' {
            return None;
        }
        if at == end || bytes[at] == b'|' {
            let cell = trim(&value[cell_start..at]);
            let cell = cell.strip_prefix(':').unwrap_or(cell);
            let cell = cell.strip_suffix(':').unwrap_or(cell);
            if cell.is_empty() || !cell.bytes().all(|b| b == b'-') {
                return None;
            }
            count += 1;
            if at == end {
                break;
            }
            cell_start = at + 1;
        }
        at += 1;
    }
    Some(count)
}
fn table_cells(line: &str) -> Vec<String> {
    let (value, start, end) = trimmed_table_span(line);
    let bytes = value.as_bytes();
    let pipe_est = bytes[start..end].iter().filter(|&&b| b == b'|').count() + 1;
    let mut cells = Vec::with_capacity(pipe_est);
    let mut unescaped = String::new();
    let mut cell_start = start;
    let mut segment_start = start;
    let mut at = start;
    loop {
        if at + 1 < end && bytes[at] == b'\\' && bytes[at + 1] == b'|' {
            unescaped.push_str(&value[segment_start..at]);
            unescaped.push('|');
            at += 2;
            segment_start = at;
            continue;
        }
        if at == end || bytes[at] == b'|' {
            let cell = if unescaped.is_empty() {
                trim(&value[cell_start..at]).to_owned()
            } else {
                unescaped.push_str(&value[segment_start..at]);
                let cell = trim(&unescaped).to_owned();
                unescaped.clear();
                cell
            };
            cells.push(cell);
            if at == end {
                break;
            }
            cell_start = at + 1;
            segment_start = cell_start;
        }
        at += 1;
    }
    cells
}
fn table_start(lines: &[&str], index: usize) -> bool {
    if !lines[index].contains('|') {
        return false;
    }
    let Some(separator) = lines.get(index + 1).map(|line| trim(line)) else {
        return false;
    };
    if !separator.contains('-') || !separator.contains('|') {
        return false;
    }
    let Some(cols) = valid_separator_columns(separator) else {
        return false;
    };
    cols == count_table_columns(lines[index])
}
fn line_kind<'a>(lines: &[&'a str], index: usize) -> LineKind<'a> {
    let value = trim(lines[index]);
    if value.is_empty() {
        return LineKind::Empty;
    }
    if let Some(language) = fence(value) {
        return LineKind::Fence(language);
    }
    if let Some((level, text)) = heading(value) {
        return LineKind::Heading(level, text);
    }
    if rule(value) {
        return LineKind::Rule;
    }
    if value.starts_with('>') {
        return LineKind::Quote;
    }
    if table_start(lines, index) {
        return LineKind::Table;
    }
    if let Some(marker) = list_marker(lines[index]) {
        return LineKind::List(marker);
    }
    LineKind::Paragraph
}

fn parse_list(
    lines: &[&str],
    index: &mut usize,
    depth: u32,
    ordered: bool,
    cancelled: &AtomicBool,
) -> Result<Bullet, i32> {
    let LineKind::List(first) = line_kind(lines, *index) else {
        return Err(COMPATIBILITY);
    };
    let mut result = Bullet {
        items: Vec::new(),
        ordered,
        depth,
        start: if ordered { first.start } else { 1 },
        children: BTreeMap::new(),
    };
    while *index < lines.len() {
        check_cancelled(cancelled)?;
        let LineKind::List(marker) = line_kind(lines, *index) else {
            break;
        };
        if marker.depth < depth {
            break;
        }
        if marker.depth > depth && !result.items.is_empty() {
            let child = parse_list(lines, index, marker.depth, marker.ordered, cancelled)?;
            result
                .children
                .entry(result.items.len() - 1)
                .or_default()
                .push(child);
            continue;
        }
        if marker.depth != depth || marker.ordered != ordered {
            break;
        }
        result.items.push(marker.text.to_owned());
        *index += 1;
    }
    Ok(result)
}

fn parse_blocks(text: &str, cancelled: &AtomicBool) -> Result<Vec<Block>, i32> {
    parse_blocks_progress(text, cancelled, &mut Progress::default())
}
#[derive(Default)]
struct Progress {
    end: usize,
    count: usize,
    tail: Option<Continuation>,
}
enum Continuation {
    Paragraph(usize, String),
    Code(usize, usize, bool),
    Table(usize, bool),
}
fn parse_blocks_progress(
    text: &str,
    cancelled: &AtomicBool,
    progress: &mut Progress,
) -> Result<Vec<Block>, i32> {
    let bytes = text.as_bytes();
    let nl_count = memchr::memchr_iter(b'\n', bytes).count();
    let mut lines: Vec<&str> = Vec::with_capacity(nl_count + 1);
    let mut offsets: Vec<usize> = Vec::with_capacity(nl_count + 1);
    let mut start_off = 0usize;
    for nl in memchr::memchr_iter(b'\n', bytes) {
        lines.push(&text[start_off..nl]);
        offsets.push(start_off);
        start_off = nl + 1;
    }
    lines.push(&text[start_off..]);
    offsets.push(start_off);
    let mut result = Vec::with_capacity((lines.len() / 3).clamp(4, 64));
    let mut index = 0;
    while index < lines.len() {
        check_cancelled(cancelled)?;
        if result.len() >= MAX_NODES {
            return Err(COMPATIBILITY);
        }
        match line_kind(&lines, index) {
            LineKind::Empty => {
                if lines[index].is_empty() && index > 0 && offsets[index] < text.len() {
                    progress.end = offsets[index] + 1;
                    progress.count = result.len();
                }
                index += 1;
            }
            LineKind::Fence(language) => {
                let opening = index;
                index += 1;
                let start = index;
                while index < lines.len() && !fence_close(lines[index]) {
                    check_cancelled(cancelled)?;
                    index += 1;
                }
                let code_slice = if start >= index {
                    ""
                } else {
                    let slice_start = offsets[start];
                    let slice_end = offsets[index - 1] + lines[index - 1].len();
                    &text[slice_start..slice_end]
                };
                if index < lines.len() {
                    index += 1;
                }
                if !trim(code_slice).is_empty() {
                    result.push(Block::Code(language.to_owned(), code_slice.to_owned()));
                    if index == lines.len() && !fence_close(lines[lines.len() - 1]) {
                        progress.tail = Some(Continuation::Code(
                            offsets[opening] + lines[opening].len() + 1,
                            offsets[lines.len() - 1],
                            trim(lines[lines.len() - 1]).bytes().any(|b| b != b'`'),
                        ));
                    }
                }
            }
            LineKind::Heading(level, value) => {
                result.push(Block::Heading(level, value.to_owned()));
                index += 1;
            }
            LineKind::Rule => {
                result.push(Block::Rule);
                index += 1;
            }
            LineKind::Quote => {
                let first_raw = trim_start(lines[index]).strip_prefix('>').unwrap();
                let first = first_raw.strip_prefix(' ').unwrap_or(first_raw);
                index += 1;
                if index >= lines.len() || !trim_start(lines[index]).starts_with('>') {
                    result.push(Block::Quote(first.to_owned()));
                } else {
                    let mut quoted = String::with_capacity(first.len() + 64);
                    quoted.push_str(first);
                    while index < lines.len() && trim_start(lines[index]).starts_with('>') {
                        check_cancelled(cancelled)?;
                        let value = trim_start(lines[index]).strip_prefix('>').unwrap();
                        quoted.push('\n');
                        quoted.push_str(value.strip_prefix(' ').unwrap_or(value));
                        index += 1;
                    }
                    result.push(Block::Quote(quoted));
                }
            }
            LineKind::Table => {
                let header = table_cells(lines[index]);
                let mut rows = Vec::new();
                index += 2;
                while index < lines.len() {
                    check_cancelled(cancelled)?;
                    let value = trim(lines[index]);
                    if value.is_empty() || !value.contains('|') {
                        break;
                    }
                    let mut cells = table_cells(value);
                    cells.resize(header.len(), String::new());
                    rows.push(cells);
                    index += 1;
                }
                result.push(Block::Table(header, rows));
                if index == lines.len()
                    && matches!(result.last(), Some(Block::Table(_, rows)) if !rows.is_empty())
                {
                    progress.tail = Some(Continuation::Table(offsets[lines.len() - 1], true));
                } else if index == lines.len() - 1 && trim(lines[index]).is_empty() {
                    progress.tail = Some(Continuation::Table(offsets[index], false));
                }
            }
            LineKind::List(marker) => result.push(Block::Bullet(parse_list(
                &lines,
                &mut index,
                marker.depth,
                marker.ordered,
                cancelled,
            )?)),
            LineKind::Paragraph => {
                let first = trim(lines[index]);
                let start = index;
                index += 1;
                while index < lines.len() && matches!(line_kind(&lines, index), LineKind::Paragraph)
                {
                    check_cancelled(cancelled)?;
                    index += 1;
                }
                let line_count = index - start;
                let (joined, last_len) = if line_count == 1 {
                    (first.to_owned(), first.len())
                } else {
                    let mut total = first.len();
                    for &line in &lines[start + 1..index] {
                        total += 1 + trim(line).len();
                    }
                    let mut buf = String::with_capacity(total);
                    buf.push_str(first);
                    let mut last_trimmed_len = first.len();
                    for &line in &lines[start + 1..index] {
                        let t = trim(line);
                        buf.push('\n');
                        buf.push_str(t);
                        last_trimmed_len = t.len();
                    }
                    (buf, last_trimmed_len)
                };
                if index == lines.len()
                    && trim(lines[lines.len() - 1])
                        .chars()
                        .next()
                        .is_some_and(|c| !"#`>-*+_|:".contains(c) && !c.is_ascii_digit())
                {
                    let completed = if line_count <= 1 {
                        String::new()
                    } else {
                        joined[..joined.len() - last_len].to_owned()
                    };
                    progress.tail =
                        Some(Continuation::Paragraph(offsets[lines.len() - 1], completed));
                }
                result.push(Block::Paragraph(joined));
            }
        }
    }
    Ok(result)
}

fn write_strings(writer: &mut Writer, values: &[String]) -> Result<(), i32> {
    if values.len() > MAX_NODES {
        return Err(COMPATIBILITY);
    }
    writer.u32(values.len() as u32)?;
    for value in values {
        writer.string(value)?;
    }
    Ok(())
}
fn write_bullet<'a>(
    writer: &mut Writer,
    value: &'a Bullet,
    mut leaves: Option<&mut Vec<&'a str>>,
    nodes: &mut usize,
    cancelled: &AtomicBool,
) -> Result<(), i32> {
    check_cancelled(cancelled)?;
    *nodes += 1;
    if *nodes > MAX_NODES {
        return Err(COMPATIBILITY);
    }
    writer.u32(3)?;
    writer.u32(u32::from(value.ordered))?;
    writer.u32(value.depth)?;
    writer.u32(value.start)?;
    write_strings(writer, &value.items)?;
    if let Some(ref mut out) = leaves {
        out.extend(value.items.iter().map(String::as_str));
    }
    writer.u32(value.children.len() as u32)?;
    for (&index, children) in &value.children {
        writer.u32(index as u32)?;
        writer.u32(children.len() as u32)?;
        for child in children {
            write_bullet(writer, child, leaves.as_deref_mut(), nodes, cancelled)?;
        }
    }
    Ok(())
}
fn write_blocks<'a>(
    writer: &mut Writer,
    blocks: &'a [Block],
    mut leaves: Option<&mut Vec<&'a str>>,
    cancelled: &AtomicBool,
) -> Result<(), i32> {
    writer.u32(blocks.len() as u32)?;
    let mut nodes = 0;
    for block in blocks {
        check_cancelled(cancelled)?;
        match block {
            Block::Bullet(value) => {
                write_bullet(writer, value, leaves.as_deref_mut(), &mut nodes, cancelled)?;
                continue;
            }
            Block::Heading(level, text) => {
                writer.u32(1)?;
                writer.u32(*level)?;
                writer.string(text)?;
                if let Some(ref mut out) = leaves {
                    out.push(text);
                }
            }
            Block::Paragraph(text) => {
                writer.u32(2)?;
                writer.string(text)?;
                if let Some(ref mut out) = leaves {
                    out.push(text);
                }
            }
            Block::Code(language, code) => {
                writer.u32(4)?;
                writer.string(language)?;
                writer.string(code)?;
            }
            Block::Quote(text) => {
                writer.u32(5)?;
                writer.string(text)?;
                if let Some(ref mut out) = leaves {
                    out.push(text);
                }
            }
            Block::Rule => writer.u32(6)?,
            Block::Table(header, rows) => {
                if rows.len() > MAX_NODES {
                    return Err(COMPATIBILITY);
                }
                writer.u32(7)?;
                write_strings(writer, header)?;
                writer.u32(rows.len() as u32)?;
                if let Some(ref mut out) = leaves {
                    out.extend(header.iter().map(String::as_str));
                }
                for row in rows {
                    check_cancelled(cancelled)?;
                    write_strings(writer, row)?;
                    if let Some(ref mut out) = leaves {
                        out.extend(row.iter().map(String::as_str));
                    }
                }
            }
        }
        nodes += 1;
        if nodes > MAX_NODES {
            return Err(COMPATIBILITY);
        }
    }
    Ok(())
}

/// Non-ASCII whitespace, digits and line separators keep Java/ICU regex semantics in Kotlin.
/// CJK Unified Ideographs are neither, so the common case skips the Unicode table lookup.
#[inline]
fn platform_sensitive(ch: char) -> bool {
    !ch.is_ascii()
        && !('\u{4e00}'..='\u{9fff}').contains(&ch)
        && (crate::java_whitespace(ch) || ch.is_numeric() || ch == '\u{0085}')
}

/// Scans POLL-byte chunks; pure ASCII chunks are vector-checked without decoding chars.
fn ensure_compatible(text: &str, cancelled: &AtomicBool) -> Result<(), i32> {
    let mut rest = text;
    while !rest.is_empty() {
        check_cancelled(cancelled)?;
        let mut end = rest.len().min(POLL);
        while !rest.is_char_boundary(end) {
            end += 1;
        }
        let (chunk, tail) = rest.split_at(end);
        if !chunk.is_ascii() && chunk.chars().any(platform_sensitive) {
            return Err(COMPATIBILITY);
        }
        rest = tail;
    }
    Ok(())
}

fn normalize_line_endings(text: &str) -> Cow<'_, str> {
    let bytes = text.as_bytes();
    let Some(first_cr) = memchr::memchr(b'\r', bytes) else {
        return Cow::Borrowed(text);
    };
    let mut out = String::with_capacity(text.len());
    out.push_str(&text[..first_cr]);
    let mut idx = first_cr;
    while idx < bytes.len() {
        // `bytes[idx] == b'\r'` is single-byte ASCII, so slice offsets stay UTF-8 aligned.
        out.push('\n');
        idx += 1;
        if idx < bytes.len() && bytes[idx] == b'\n' {
            idx += 1;
        }
        if idx >= bytes.len() {
            break;
        }
        match memchr::memchr(b'\r', &bytes[idx..]) {
            Some(rel) => {
                out.push_str(&text[idx..idx + rel]);
                idx += rel;
            }
            None => {
                out.push_str(&text[idx..]);
                break;
            }
        }
    }
    Cow::Owned(out)
}

fn write_document(writer: &mut Writer, text: &str, cancelled: &AtomicBool) -> Result<(), i32> {
    ensure_compatible(text, cancelled)?;
    let normalized = normalize_line_endings(text);
    writer
        .bytes
        .reserve(normalized.len().saturating_mul(2).clamp(256, 64 * 1024));
    let blocks = parse_blocks(&normalized, cancelled)?;
    let mut leaves = Vec::with_capacity(blocks.len());
    write_blocks(writer, &blocks, Some(&mut leaves), cancelled)?;
    let mut seen = HashSet::with_capacity(leaves.len());
    leaves.retain(|leaf| {
        leaf.bytes()
            .any(|b| matches!(b, b'\\' | b'`' | b'*' | b'_' | b'~' | b'[' | b'/'))
            && seen.insert(*leaf)
    });
    if leaves.len() > MAX_NODES {
        return Err(COMPATIBILITY);
    }
    writer.u32(leaves.len() as u32)?;
    let mut units_buf = Vec::with_capacity(if leaves.is_empty() { 0 } else { 128 });
    let mut runs_buf = Vec::with_capacity(if leaves.is_empty() { 0 } else { 8 });
    let mut scratch_buf = Vec::new();
    for text in leaves {
        check_cancelled(cancelled)?;
        parse_str_inline_reusing(
            text,
            cancelled,
            &mut units_buf,
            &mut runs_buf,
            &mut scratch_buf,
        )?;
        writer.string(text)?;
        writer.u32(runs_buf.len() as u32)?;
        for run in &runs_buf {
            writer.string(&run.text)?;
            writer.u32(run.style)?;
            writer.string(run.link.as_deref().unwrap_or(""))?;
        }
    }
    Ok(())
}

#[cfg_attr(feature = "rust-app", derive(Clone, Debug, PartialEq, Eq))]
pub struct InlineRun {
    pub text: String,
    pub style: u32,
    pub link: Option<String>,
}

fn image_segments(units: &[u16], streaming: bool, writer: &mut Writer) -> Result<(), i32> {
    let mut i = 0;
    let mut fence = 0;
    let mut matches = Vec::new();
    let mut alt_end = None;
    let mut url_end = 0;
    let lower = |c: u16| if (65..=90).contains(&c) { c + 32 } else { c };
    while i < units.len() {
        if i == 0 || units[i - 1] == 10 {
            let marker = if units.get(i..i + 3) == Some(&[96, 96, 96]) {
                96
            } else if units.get(i..i + 3) == Some(&[126, 126, 126]) {
                126
            } else {
                0
            };
            if marker != 0 {
                fence = if fence == marker {
                    0
                } else if fence == 0 {
                    marker
                } else {
                    fence
                };
            }
        }
        if fence == 0
            && units[i] == 92
            && i + 1 < units.len()
            && matches!(units[i + 1], 96 | 92 | 33)
        {
            i += 2;
            continue;
        }
        if fence == 0 && units[i] == 96 {
            let mut opening = i + 1;
            while opening < units.len() && units[opening] == 96 {
                opening += 1;
            }
            let mut next = opening;
            let mut span_end = opening;
            while next < units.len() && units[next] != 10 {
                if units[next] != 96 {
                    next += 1;
                    continue;
                }
                let mut closing = next + 1;
                while closing < units.len() && units[closing] == 96 {
                    closing += 1;
                }
                if closing - next == opening - i {
                    span_end = closing;
                    break;
                }
                next = closing;
            }
            if span_end == opening && streaming && next == units.len() {
                span_end = next;
            }
            i = span_end;
            continue;
        }
        if fence == 0 && units.get(i..i + 2) == Some(&[33, 91]) {
            // Nested markers before the next bracket all share that same bracket.
            // Use len as the sentinel so a missing bracket is only searched for once.
            let alt_start = i + 2;
            let close = match alt_end {
                Some(close) if close >= alt_start => close,
                _ => {
                    let close = units[alt_start..]
                        .iter()
                        .position(|&c| c == 93)
                        .map_or(units.len(), |n| alt_start + n);
                    alt_end = Some(close);
                    close
                }
            };
            if close < units.len() {
                if units.get(close + 1) == Some(&40) {
                    let start = close + 2;
                    // A later marker within the same unfinished URL shares its delimiter.
                    url_end = url_end.max(start);
                    while url_end < units.len() && !matches!(units[url_end], 9..=13 | 32 | 41) {
                        url_end += 1;
                    }
                    let end = url_end;
                    if end > start && units.get(end) == Some(&41) {
                        let url = &units[start..end];
                        let renderable = [b"http://".as_slice(), b"https://", b"data:image/"]
                            .iter()
                            .any(|prefix| {
                                url.len() >= prefix.len()
                                    && url.iter().zip(*prefix).all(|(&c, &b)| lower(c) == b as u16)
                            });
                        if renderable {
                            matches.push([i, end + 1, i + 2, close - i - 2, start, end - start]);
                            i = end + 1;
                            continue;
                        }
                        if matches!(lower(url[0]), 104 | 100)
                            && url.iter().take(11).any(|&c| c >= 128)
                        {
                            return Err(COMPATIBILITY);
                        }
                    }
                }
            }
        }
        i += 1;
    }
    writer.u32(matches.len() as u32)?;
    for row in matches {
        for value in row {
            writer.u32(value as u32)?;
        }
    }
    Ok(())
}

fn runtime(op: u32, units: &[u16], parameter: usize, flag: bool) -> Result<Vec<u8>, i32> {
    if op == 4 {
        if units.iter().any(|&c| c == 10 || c == 124) {
            return Err(COMPATIBILITY);
        }
        return Ok(Vec::new());
    }
    if op == 3 {
        let mut writer = Writer::new(MAX_RESPONSE);
        writer.bytes.reserve((units.len() / 2).clamp(64, 16 * 1024));
        image_segments(units, flag, &mut writer)?;
        return Ok(writer.bytes);
    }
    let cancelled = AtomicBool::new(false);
    let mut writer = Writer::new(MAX_RESPONSE);
    if matches!(op, 1 | 2) {
        writer
            .bytes
            .reserve(units.len().saturating_mul(2).clamp(128, 32 * 1024));
    }
    match op {
        1 => {
            let text = utf16_units_to_string(units)?;
            ensure_compatible(&text, &cancelled)?;
            let mut progress = Progress::default();
            let blocks = parse_blocks_progress(&text, &cancelled, &mut progress)?;
            writer.u32(text[..progress.end].encode_utf16().count() as u32)?;
            writer.u32(progress.count as u32)?;
            write_blocks(&mut writer, &blocks, None, &cancelled)?;
            let units_at =
                |offset: usize| text[..offset.min(text.len())].encode_utf16().count() as u32;
            match progress.tail {
                Some(Continuation::Paragraph(start, completed)) => {
                    writer.u32(1)?;
                    writer.u32(units_at(start))?;
                    writer.string(&completed)?;
                }
                Some(Continuation::Code(body, start, body_line)) => {
                    writer.u32(2)?;
                    writer.u32(units_at(body))?;
                    writer.u32(units_at(start))?;
                    writer.u32(u32::from(body_line))?;
                }
                Some(Continuation::Table(start, partial)) => {
                    writer.u32(3)?;
                    writer.u32(units_at(start))?;
                    writer.u32(u32::from(partial))?;
                }
                None => writer.u32(0)?,
            }
        }
        2 => {
            if !valid_utf16(units) {
                return Err(COMPATIBILITY);
            }
            let runs = InlineParser::from_units(units, &cancelled).parse()?;
            writer.u32(runs.len() as u32)?;
            for run in runs {
                writer.string(&run.text)?;
                writer.u32(run.style)?;
                writer.string(run.link.as_deref().unwrap_or(""))?;
            }
        }
        5 => {
            let mut start = 0;
            if flag {
                let Some(newline) = units[parameter.min(units.len())..]
                    .iter()
                    .position(|&c| c == 10)
                    .map(|n| n + parameter)
                else {
                    writer.u32(0)?;
                    writer.u32(1)?;
                    return Ok(writer.bytes);
                };
                start = newline + 1;
            }
            loop {
                let end = units[start..]
                    .iter()
                    .position(|&c| c == 10)
                    .map(|n| start + n)
                    .unwrap_or(units.len());
                let mut line = &units[start..end];
                while line.first().is_some_and(|&c| unit_space(c)) {
                    line = &line[1..];
                }
                while line.last().is_some_and(|&c| unit_space(c)) {
                    line = &line[..line.len() - 1];
                }
                if line.len() >= 3 && line.iter().all(|&c| c == 96) {
                    return Err(COMPATIBILITY);
                }
                if end == units.len() {
                    writer.u32(start as u32)?;
                    writer.u32(u32::from(line.iter().any(|&c| c != 96)))?;
                    break;
                }
                start = end + 1;
            }
        }
        6 => {
            let text = String::from_utf16(units).map_err(|_| COMPATIBILITY)?;
            let mut lines = text.split('\n').peekable();
            let mut rows = Vec::new();
            let mut start_units = 0;
            let mut partial = None;
            while let Some(line) = lines.next() {
                let last = lines.peek().is_none();
                let row = trim(line);
                if row.is_empty() {
                    if !last {
                        return Err(COMPATIBILITY);
                    }
                } else {
                    if !row.contains('|') {
                        return Err(COMPATIBILITY);
                    }
                    let mut cells = table_cells(row);
                    cells.resize(parameter, String::new());
                    if last {
                        partial = Some(cells);
                    } else {
                        rows.push(cells);
                    }
                }
                if !last {
                    start_units += line.encode_utf16().count() + 1;
                }
            }
            writer.u32(start_units as u32)?;
            writer.u32(rows.len() as u32)?;
            for row in &rows {
                write_strings(&mut writer, row)?;
            }
            writer.u32(u32::from(partial.is_some()))?;
            if let Some(cells) = partial {
                write_strings(&mut writer, &cells)?;
            }
        }
        _ => return Err(STATUS_REQUEST_ERROR),
    }
    Ok(writer.bytes)
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_markdown_runtime(
    op: u32,
    source: *const u16,
    len: usize,
    parameter: usize,
    flag: bool,
    output: *mut SearchBuffer,
) -> i32 {
    if output.is_null() || source.is_null() && len != 0 {
        return STATUS_REQUEST_ERROR;
    }
    unsafe {
        output.write(SearchBuffer {
            data: ptr::null_mut(),
            len: 0,
        });
    }
    let units = if len == 0 {
        &[]
    } else {
        unsafe { slice::from_raw_parts(source, len) }
    };
    match catch_unwind(AssertUnwindSafe(|| runtime(op, units, parameter, flag))) {
        Ok(Ok(bytes)) => {
            let bytes = bytes.into_boxed_slice();
            let len = bytes.len();
            unsafe {
                output.write(SearchBuffer {
                    data: Box::into_raw(bytes).cast(),
                    len,
                });
            }
            STATUS_OK
        }
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}

const MAX_INLINE_BATCH_ITEMS: usize = 512;

fn parse_inline_batch(request: &[u8]) -> Result<Vec<u8>, i32> {
    if request.len() < 4 || request.len() > MAX_REQUEST {
        return Err(STATUS_REQUEST_ERROR);
    }
    let count = u32::from_le_bytes(
        request[0..4]
            .try_into()
            .map_err(|_| STATUS_REQUEST_ERROR)?,
    ) as usize;
    if count > MAX_INLINE_BATCH_ITEMS {
        return Err(STATUS_REQUEST_ERROR);
    }
    let cancelled = AtomicBool::new(false);
    let mut writer = Writer::new(MAX_RESPONSE);
    writer
        .bytes
        .reserve(request.len().saturating_mul(2).clamp(128, 64 * 1024));
    writer.u32(count as u32)?;

    let mut units_buf = Vec::with_capacity(256);
    let mut runs_buf = Vec::with_capacity(16);
    let mut scratch_buf = Vec::with_capacity(256);
    let mut at = 4usize;

    for _ in 0..count {
        let len_end = at.checked_add(4).ok_or(STATUS_REQUEST_ERROR)?;
        if len_end > request.len() {
            return Err(STATUS_REQUEST_ERROR);
        }
        let len = u32::from_le_bytes(
            request[at..len_end]
                .try_into()
                .map_err(|_| STATUS_REQUEST_ERROR)?,
        ) as usize;
        let data_end = len_end.checked_add(len).ok_or(STATUS_REQUEST_ERROR)?;
        if data_end > request.len() {
            return Err(STATUS_REQUEST_ERROR);
        }
        let raw = &request[len_end..data_end];
        at = data_end;
        if raw.len() > MAX_DOCUMENT {
            writer.u32(COMPATIBILITY as u32)?;
            continue;
        }
        let Ok(text) = std::str::from_utf8(raw) else {
            writer.u32(COMPATIBILITY as u32)?;
            continue;
        };
        match parse_str_inline_reusing(text, &cancelled, &mut units_buf, &mut runs_buf, &mut scratch_buf) {
            Ok(()) => {
                writer.u32(STATUS_OK as u32)?;
                writer.u32(runs_buf.len() as u32)?;
                for run in &runs_buf {
                    writer.string(&run.text)?;
                    writer.u32(run.style)?;
                    writer.string(run.link.as_deref().unwrap_or(""))?;
                }
            }
            Err(COMPATIBILITY) => {
                writer.u32(COMPATIBILITY as u32)?;
            }
            Err(status) => return Err(status),
        }
    }
    if at != request.len() {
        return Err(STATUS_REQUEST_ERROR);
    }
    Ok(writer.bytes)
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_markdown_inline_batch(
    request: *const u8,
    len: usize,
    output: *mut SearchBuffer,
) -> i32 {
    if output.is_null() || request.is_null() || len < 4 || len > MAX_REQUEST {
        return STATUS_REQUEST_ERROR;
    }
    unsafe {
        output.write(SearchBuffer {
            data: ptr::null_mut(),
            len: 0,
        });
    }
    let bytes = unsafe { slice::from_raw_parts(request, len) };
    match catch_unwind(AssertUnwindSafe(|| parse_inline_batch(bytes))) {
        Ok(Ok(out)) => {
            let out = out.into_boxed_slice();
            let out_len = out.len();
            unsafe {
                output.write(SearchBuffer {
                    data: Box::into_raw(out).cast(),
                    len: out_len,
                });
            }
            STATUS_OK
        }
        Ok(Err(status)) => status,
        Err(_) => STATUS_PANIC,
    }
}
fn valid_utf16(units: &[u16]) -> bool {
    let mut index = 0;
    while index < units.len() {
        let unit = units[index];
        if (0xD800..=0xDBFF).contains(&unit) {
            if index + 1 >= units.len() || !(0xDC00..=0xDFFF).contains(&units[index + 1]) {
                return false;
            }
            index += 2;
        } else if (0xDC00..=0xDFFF).contains(&unit) {
            return false;
        } else {
            index += 1;
        }
    }
    true
}

struct InlineParser<'a> {
    text: Cow<'a, [u16]>,
    runs: Vec<InlineRun>,
    scratch: Vec<u16>,
    failed: [Option<(usize, usize)>; 6],
    cancelled: &'a AtomicBool,
}
const ROOTS: [&str; 9] = [
    "~/",
    "./",
    "file://",
    "/sdcard/",
    "/storage/emulated/",
    "/storage/self/primary/",
    "/data/data/",
    "/data/local/tmp/",
    "/data/user/",
];
#[inline]
fn unit_space(unit: u16) -> bool {
    if unit < 0x80 {
        return matches!(unit, 0x09..=0x0d | 0x1c..=0x20);
    }
    char::from_u32(unit as u32).is_some_and(crate::java_whitespace)
}

#[inline]
fn is_inline_trigger(unit: u16, check_autolink: bool) -> bool {
    matches!(unit, 92 | 96 | 42 | 95 | 126 | 91)
        || (check_autolink && matches!(unit, 104 | 47 | 46 | 102))
}

#[inline]
fn utf16_units_to_string(units: &[u16]) -> Result<String, i32> {
    if units.iter().all(|&u| u < 0x80) {
        let mut s = String::with_capacity(units.len());
        // SAFETY: all units are verified `< 0x80` (pure 1-byte ASCII UTF-8).
        let bytes = unsafe { s.as_mut_vec() };
        bytes.extend(units.iter().map(|&u| u as u8));
        return Ok(s);
    }
    String::from_utf16(units).map_err(|_| COMPATIBILITY)
}

fn unit_ascii_word(unit: u16) -> bool {
    matches!(unit, 0x41..=0x5a | 0x61..=0x7a | 0x30..=0x39 | 0x5f)
}

fn push_inline_units(
    runs: &mut Vec<InlineRun>,
    units: &[u16],
    style: u32,
    link: Option<&str>,
) -> Result<(), i32> {
    if units.is_empty() {
        return Ok(());
    }
    if runs.len() >= MAX_NODES {
        return Err(COMPATIBILITY);
    }
    let text = utf16_units_to_string(units)?;
    runs.push(InlineRun {
        text,
        style,
        link: link.map(str::to_owned),
    });
    Ok(())
}

fn parse_str_inline_reusing(
    text: &str,
    cancelled: &AtomicBool,
    units_buf: &mut Vec<u16>,
    runs_buf: &mut Vec<InlineRun>,
    scratch_buf: &mut Vec<u16>,
) -> Result<(), i32> {
    units_buf.clear();
    if text.is_ascii() {
        units_buf.extend(text.bytes().map(u16::from));
    } else {
        units_buf.extend(text.encode_utf16());
    }
    runs_buf.clear();
    scratch_buf.clear();
    let mut parser = InlineParser {
        text: Cow::Borrowed(units_buf),
        runs: std::mem::take(runs_buf),
        scratch: std::mem::take(scratch_buf),
        failed: [None; 6],
        cancelled,
    };
    let res = parser.emit(0, parser.text.len(), 0, None, 0);
    *runs_buf = parser.runs;
    *scratch_buf = parser.scratch;
    res
}

impl<'a> InlineParser<'a> {
    #[cfg(any(test, feature = "rust-app"))]
    fn new(text: &str, cancelled: &'a AtomicBool) -> Self {
        let mut units = Vec::with_capacity(text.len());
        if text.is_ascii() {
            units.extend(text.bytes().map(u16::from));
        } else {
            units.extend(text.encode_utf16());
        }
        Self {
            text: Cow::Owned(units),
            runs: Vec::new(),
            scratch: Vec::new(),
            failed: [None; 6],
            cancelled,
        }
    }
    fn from_units(units: &'a [u16], cancelled: &'a AtomicBool) -> Self {
        Self {
            text: Cow::Borrowed(units),
            runs: Vec::new(),
            scratch: Vec::new(),
            failed: [None; 6],
            cancelled,
        }
    }
    fn parse(mut self) -> Result<Vec<InlineRun>, i32> {
        self.emit(0, self.text.len(), 0, None, 0)?;
        Ok(self.runs)
    }
    fn closing(
        &mut self,
        marker: u16,
        width: usize,
        from: usize,
        to: usize,
    ) -> Result<Option<usize>, i32> {
        let slot = match (marker, width) {
            (96, _) => 0,
            (42, 1) => 1,
            (42, _) => 2,
            (95, 1) => 3,
            (95, _) => 4,
            (126, _) => 5,
            _ => return Err(COMPATIBILITY),
        };
        if let Some((failed_from, failed_to)) = self.failed[slot] {
            if to == failed_to
                && from >= failed_from
                && !(from > failed_from && from > 0 && self.text[from - 1] == 92)
            {
                return Ok(None);
            }
        }
        let mut at = from;
        while at < to {
            if at % POLL == 0 {
                check_cancelled(self.cancelled)?;
            }
            let c = self.text[at];
            if c != 92 && c != marker {
                let poll_end = ((at / POLL) + 1).saturating_mul(POLL).min(to);
                let mut next = at + 1;
                while next < poll_end && self.text[next] != 92 && self.text[next] != marker {
                    next += 1;
                }
                at = next;
                continue;
            }
            if c == 92 && at + 1 < to {
                at += 2;
                continue;
            }
            if c == marker {
                let mut end = at + 1;
                while end < to && self.text[end] == marker {
                    if end % POLL == 0 {
                        check_cancelled(self.cancelled)?;
                    }
                    end += 1;
                }
                let available = end - at;
                let has_width = if width == 1 {
                    available == 1
                } else {
                    available >= width
                };
                if (at == 0 || self.text[at - 1] != marker) && has_width {
                    return Ok(Some(at));
                }
                at = end;
            } else {
                at += 1;
            }
        }
        if self.failed[slot].is_none_or(|(previous, _)| from < previous) {
            self.failed[slot] = Some((from, to));
        }
        Ok(None)
    }
    fn starts(&self, at: usize, to: usize, value: &str) -> bool {
        let bytes = value.as_bytes();
        at + bytes.len() <= to
            && bytes
                .iter()
                .enumerate()
                .all(|(i, &b)| self.text[at + i] == b as u16)
    }
    fn starts_url(&self, at: usize, to: usize) -> bool {
        (at == 0 || !unit_ascii_word(self.text[at - 1]))
            && (self.starts(at, to, "https://") || self.starts(at, to, "http://"))
    }
    fn starts_path(&self, at: usize, to: usize) -> bool {
        (at == 0 || (!unit_ascii_word(self.text[at - 1]) && !matches!(self.text[at - 1], 47 | 46)))
            && ROOTS.iter().any(|root| self.starts(at, to, root))
    }
    fn target_end(&self, from: usize, to: usize, path: bool) -> Result<usize, i32> {
        let mut end = from;
        let (mut opens, mut closes) = (0, 0);
        while end < to {
            if end % POLL == 0 {
                check_cancelled(self.cancelled)?;
            }
            let c = self.text[end];
            if unit_space(c)
                || matches!(c, 34 | 60 | 62 | 96)
                || (path
                    && matches!(
                        c,
                        0xff0c
                            | 0x3002
                            | 0xff1b
                            | 0xff1a
                            | 0x3001
                            | 0xff09
                            | 0x300b
                            | 0x3011
                            | 0x300d
                    ))
            {
                break;
            }
            if c == 40 {
                opens += 1;
            }
            if c == 41 {
                closes += 1;
            }
            end += 1;
        }
        let minimum = if path && matches!(self.text[from], 126 | 46) { from + 2 } else { from };
        while end > minimum {
            if end % POLL == 0 {
                check_cancelled(self.cancelled)?;
            }
            let c = self.text[end - 1];
            if matches!(c, 46 | 44 | 59 | 58 | 33 | 63 | 42 | 95 | 126 | 39 | 34)
                || (path && c == 47)
            {
                end -= 1;
                continue;
            }
            if c == 41 && closes > opens {
                closes -= 1;
                end -= 1;
                continue;
            }
            break;
        }
        Ok(end)
    }
    fn link(&self, start: usize, to: usize) -> Result<Option<(usize, usize, String, usize)>, i32> {
        let mut cursor = start + 1;
        while cursor < to {
            if cursor % POLL == 0 {
                check_cancelled(self.cancelled)?;
            }
            if self.text[cursor] == 92 && cursor + 1 < to {
                cursor += 2;
                continue;
            }
            if self.text[cursor] == 91 {
                return Ok(None);
            }
            if self.text[cursor] == 93 {
                break;
            }
            cursor += 1;
        }
        if cursor >= to || cursor == start + 1 || cursor + 1 >= to || self.text[cursor + 1] != 40 {
            return Ok(None);
        }
        let mut end = cursor + 2;
        while end < to {
            if end % POLL == 0 {
                check_cancelled(self.cancelled)?;
            }
            if self.text[end] == 41 {
                break;
            }
            if self.text[end] == 92 && end + 1 < to {
                end += 1;
            }
            end += 1;
        }
        if end >= to {
            return Ok(None);
        }
        let target = String::from_utf16(&self.text[cursor + 2..end]).map_err(|_| COMPATIBILITY)?;
        let target = trim(&target);
        if target.is_empty() {
            return Ok(None);
        }
        Ok(Some((start + 1, cursor, target.to_owned(), end + 1)))
    }
    fn emit(
        &mut self,
        from: usize,
        to: usize,
        style: u32,
        link: Option<&str>,
        depth: usize,
    ) -> Result<(), i32> {
        check_cancelled(self.cancelled)?;
        if depth > 32 {
            return Err(COMPATIBILITY);
        }
        // Keep plain unescaped spans borrowed in `self.text[plain_start..at]`; materialize
        // into the shared `self.scratch` buffer only when an escape or unclosed marker occurs.
        let mut plain_start = from;
        let mut using_scratch = false;
        let mut at = from;
        let flush = |runs: &mut Vec<InlineRun>,
                     text: &[u16],
                     scratch: &mut Vec<u16>,
                     using_scratch: &mut bool,
                     plain_start: usize,
                     end: usize|
         -> Result<(), i32> {
            if *using_scratch {
                push_inline_units(runs, scratch, style, link)?;
                scratch.clear();
                *using_scratch = false;
            } else if plain_start < end {
                push_inline_units(runs, &text[plain_start..end], style, link)?;
            }
            Ok(())
        };
        let check_autolink = link.is_none();
        while at < to {
            if at % POLL == 0 {
                check_cancelled(self.cancelled)?;
            }
            let c = self.text[at];
            if !is_inline_trigger(c, check_autolink) {
                let poll_end = ((at / POLL) + 1).saturating_mul(POLL).min(to);
                let mut end = at + 1;
                while end < poll_end && !is_inline_trigger(self.text[end], check_autolink) {
                    end += 1;
                }
                if using_scratch {
                    self.scratch.extend_from_slice(&self.text[at..end]);
                }
                at = end;
                continue;
            }
            if c == 92
                && at + 1 < to
                && matches!(
                    self.text[at + 1],
                    42 | 95 | 96 | 126 | 91 | 93 | 40 | 41 | 92
                )
            {
                if !using_scratch {
                    self.scratch.clear();
                    self.scratch.extend_from_slice(&self.text[plain_start..at]);
                    using_scratch = true;
                }
                self.scratch.push(self.text[at + 1]);
                at += 2;
                continue;
            }
            if c == 96 {
                if let Some(close) = self.closing(c, 1, at + 1, to)? {
                    flush(
                        &mut self.runs,
                        &self.text,
                        &mut self.scratch,
                        &mut using_scratch,
                        plain_start,
                        at,
                    )?;
                    self.scratch.clear();
                    self.scratch.reserve(close - at + 1);
                    self.scratch.push(0x2009);
                    self.scratch.extend_from_slice(&self.text[at + 1..close]);
                    self.scratch.push(0x2009);
                    push_inline_units(&mut self.runs, &self.scratch, style | 8, link)?;
                    self.scratch.clear();
                    at = close + 1;
                    plain_start = at;
                    continue;
                }
            } else if c == 42 || c == 95 || (c == 126 && at + 1 < to && self.text[at + 1] == 126) {
                let width = if at + 1 < to && self.text[at + 1] == c {
                    2
                } else {
                    1
                };
                if let Some(close) = self.closing(c, width, at + width, to)? {
                    flush(
                        &mut self.runs,
                        &self.text,
                        &mut self.scratch,
                        &mut using_scratch,
                        plain_start,
                        at,
                    )?;
                    let inner = if c == 126 {
                        (style | 4) & !16
                    } else {
                        style | if width == 2 { 1 } else { 2 }
                    };
                    self.emit(at + width, close, inner, link, depth + 1)?;
                    at = close + width;
                    plain_start = at;
                    continue;
                }
                if using_scratch {
                    self.scratch.extend_from_slice(&self.text[at..at + width]);
                }
                at += width;
                continue;
            } else if c == 91 {
                if let Some((start, end, target, next)) = self.link(at, to)? {
                    flush(
                        &mut self.runs,
                        &self.text,
                        &mut self.scratch,
                        &mut using_scratch,
                        plain_start,
                        at,
                    )?;
                    let path = ROOTS.iter().any(|root| target.starts_with(root))
                        || (!target.starts_with(['/', '#'])
                            && !target.split('/').next().unwrap_or_default().contains(':')
                            && (target.contains('/') || target.rsplit_once('.').is_some_and(|(name, ext)| {
                                !name.is_empty() && !ext.is_empty()
                            })));
                    let styled = if path {
                        style | 32
                    } else {
                        (style | 16 | 32) & !4
                    };
                    let target = if path && !target.starts_with("file:") {
                        let mut full = String::with_capacity(5 + target.len());
                        full.push_str("file:");
                        full.push_str(&target);
                        full
                    } else {
                        target
                    };
                    self.emit(start, end, styled, Some(&target), depth + 1)?;
                    at = next;
                    plain_start = at;
                    continue;
                }
            }
            if link.is_none()
                && ((c == 104 && self.starts_url(at, to))
                    || (matches!(c, 47 | 46 | 126 | 102) && self.starts_path(at, to)))
            {
                let path = c != 104;
                let end = self.target_end(at, to, path)?;
                if end > at {
                    flush(
                        &mut self.runs,
                        &self.text,
                        &mut self.scratch,
                        &mut using_scratch,
                        plain_start,
                        at,
                    )?;
                    let units = &self.text[at..end];
                    let mut target =
                        String::with_capacity(if path { 5 + units.len() } else { units.len() });
                    if path && c != 102 {
                        target.push_str("file:");
                    }
                    if units.iter().all(|&u| u < 0x80) {
                        target.extend(units.iter().map(|&u| u as u8 as char));
                    } else {
                        for decoded in std::char::decode_utf16(units.iter().copied()) {
                            target.push(decoded.map_err(|_| COMPATIBILITY)?);
                        }
                    }
                    let styled = if path {
                        style | 32
                    } else {
                        (style | 16 | 32) & !4
                    };
                    push_inline_units(&mut self.runs, units, styled, Some(&target))?;
                    at = end;
                    plain_start = at;
                    continue;
                }
            }
            if using_scratch {
                self.scratch.push(c);
            }
            at += 1;
        }
        flush(
            &mut self.runs,
            &self.text,
            &mut self.scratch,
            &mut using_scratch,
            plain_start,
            at,
        )
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn platform_sensitive_matches_the_original_per_char_rule_for_every_scalar() {
        for code in 0..=0x10FFFFu32 {
            let Some(ch) = char::from_u32(code) else {
                continue;
            };
            let original = (!ch.is_ascii() && (crate::java_whitespace(ch) || ch.is_numeric()))
                || matches!(ch, '\u{0085}' | '\u{2028}' | '\u{2029}');
            assert_eq!(platform_sensitive(ch), original, "U+{code:04X}");
        }
    }

    #[test]
    #[ignore = "host timing probe: cargo test --release -- --ignored --nocapture"]
    fn compatibility_scan_timing_probe() {
        let never = AtomicBool::new(false);
        let original = |text: &str| -> Result<(), i32> {
            for (index, ch) in text.char_indices() {
                if index % POLL == 0 {
                    check_cancelled(&never)?;
                }
                if (!ch.is_ascii() && (crate::java_whitespace(ch) || ch.is_numeric()))
                    || matches!(ch, '\u{0085}' | '\u{2028}' | '\u{2029}')
                {
                    return Err(COMPATIBILITY);
                }
            }
            Ok(())
        };
        let samples = [
            (
                "ascii",
                "fn main() { println!(\"hello\"); } // code\n".repeat(3000),
            ),
            (
                "cjk",
                "这是一段用于测试的中文回复，包含标点符号与说明。\n".repeat(3000),
            ),
        ];
        for (name, text) in &samples {
            let time = |f: &dyn Fn(&str) -> Result<(), i32>| {
                let start = std::time::Instant::now();
                for _ in 0..200 {
                    std::hint::black_box(f(std::hint::black_box(text)).unwrap());
                }
                start.elapsed().as_secs_f64() * 1e6 / 200.0
            };
            let old = time(&original);
            let new = time(&|t| ensure_compatible(t, &never));
            println!(
                "{name} {} KiB: per-char {old:.1} us, chunked {new:.1} us",
                text.len() / 1024
            );
        }
    }

    #[test]
    fn chunked_compatibility_scan_sees_characters_across_poll_boundaries() {
        let never = AtomicBool::new(false);
        for pad in POLL - 4..=POLL + 1 {
            let base = "a".repeat(pad);
            assert!(ensure_compatible(&format!("{base}中文\u{1F600}"), &never).is_ok());
            assert_eq!(
                ensure_compatible(&format!("{base}中\u{3000}"), &never),
                Err(COMPATIBILITY)
            );
            assert_eq!(
                ensure_compatible(&format!("{base}\u{0663}"), &never),
                Err(COMPATIBILITY)
            );
            assert_eq!(
                ensure_compatible(&format!("{base}\u{0085}"), &never),
                Err(COMPATIBILITY)
            );
        }
        assert!(ensure_compatible("", &never).is_ok());
        let cancelled = AtomicBool::new(true);
        assert!(ensure_compatible("abc", &cancelled).is_err());
    }

    #[test]
    fn table_header_counters_and_inline_scratch_match_existing_semantics() {
        for (header, sep, expected) in [
            ("| A | B |", "| --- | :--- |", true),
            ("| A\\|B | C |", "| --- | ---: |", true),
            ("| A | B | C |", "| --- | --- |", false),
            ("| A | B |", "| --- | \\| |", false),
            ("no pipes", "---", false),
        ] {
            let lines = [header, sep];
            let sep_trim = trim(sep);
            let old_valid =
                header.contains('|') && sep_trim.contains('-') && sep_trim.contains('|') && {
                    let cells = table_cells(sep_trim);
                    cells.iter().all(|cell| {
                        let v = cell.strip_prefix(':').unwrap_or(cell);
                        let v = v.strip_suffix(':').unwrap_or(v);
                        !v.is_empty() && v.bytes().all(|b| b == b'-')
                    }) && cells.len() == table_cells(header).len()
                };
            assert_eq!(table_start(&lines, 0), expected, "{header}");
            assert_eq!(old_valid, expected, "{header}");
            assert_eq!(count_table_columns(header), table_cells(header).len());
        }
        let never = AtomicBool::new(false);
        let runs = InlineParser::new(
            r"plain \*esc `code` **bold \*x** [link](https://example.com) /sdcard/a.txt",
            &never,
        )
        .parse()
        .unwrap();
        assert_eq!(runs[0].text, "plain *esc ");
        assert_eq!(runs[1].text, "\u{2009}code\u{2009}");
        assert_eq!(runs[1].style, 8);
        assert_eq!(runs[3].text, "bold *x");
        assert_eq!(runs[3].style, 1);
        assert_eq!(runs[5].link.as_deref(), Some("https://example.com"));
        assert_eq!(runs[7].link.as_deref(), Some("file:/sdcard/a.txt"));

        let paths = InlineParser::new("~/项目。./doc/ file:///sdcard/a+b [目录](./out) ../skip", &never)
            .parse()
            .unwrap();
        assert_eq!(
            paths.iter().filter_map(|run| run.link.as_deref()).collect::<Vec<_>>(),
            ["file:~/项目", "file:./doc", "file:///sdcard/a+b", "file:./out"]
        );

        let unclosed = InlineParser::new(r"a \* b **unclosed", &never)
            .parse()
            .unwrap();
        assert_eq!(unclosed.len(), 1);
        assert_eq!(unclosed[0].text, "a * b **unclosed");
    }

    fn strings<'a>(input: &mut crate::Input<'a>) -> Vec<&'a str> {
        (0..input.u32().unwrap())
            .map(|_| input.string().unwrap())
            .collect()
    }

    #[test]
    fn streaming_suffix_handles_code_fences_and_table_rows() {
        let code: Vec<u16> = "😀".encode_utf16().collect();
        assert_eq!(
            runtime(5, &code, 0, true).unwrap(),
            [0, 0, 0, 0, 1, 0, 0, 0]
        );
        let close: Vec<u16> = "\n```".encode_utf16().collect();
        assert_eq!(runtime(5, &close, 0, true), Err(COMPATIBILITY));

        let table: Vec<u16> = "| 😀 | b |\n| c |".encode_utf16().collect();
        let bytes = runtime(6, &table, 2, false).unwrap();
        let mut row = crate::Input {
            bytes: &bytes,
            at: 0,
        };
        assert_eq!(
            row.u32().unwrap(),
            "| 😀 | b |\n".encode_utf16().count() as u32
        );
        assert_eq!(row.u32().unwrap(), 1);
        assert_eq!(strings(&mut row), ["😀", "b"]);
        assert_eq!(row.u32().unwrap(), 1);
        assert_eq!(strings(&mut row), ["c", ""]);
    }

    #[test]
    fn escaped_pipes_keep_the_command_in_one_table_cell() {
        let source =
            "| command | detail |\n| --- | --- |\n| `ls /sdcard/Download \\| head` | files |";
        let blocks = parse_blocks(source, &AtomicBool::new(false)).unwrap();
        let [Block::Table(header, rows)] = blocks.as_slice() else {
            panic!("expected one table");
        };
        assert_eq!(header, &["command", "detail"]);
        assert_eq!(rows, &[vec!["`ls /sdcard/Download | head`", "files"]]);
    }

    #[test]
    fn body_rows_keep_the_header_width() {
        let source = "| a | b |\n| --- | --- |\n| full | row |\n| short |\n| extra | row | ignored |\n| `raw | pipe` | ignored |";
        let blocks = parse_blocks(source, &AtomicBool::new(false)).unwrap();
        let [Block::Table(header, rows)] = blocks.as_slice() else {
            panic!("expected one table");
        };
        assert_eq!(header, &["a", "b"]);
        assert_eq!(
            rows,
            &[
                vec!["full", "row"],
                vec!["short", ""],
                vec!["extra", "row"],
                vec!["`raw", "pipe`"],
            ]
        );
    }

    #[test]
    fn escaped_final_pipes_and_code_backslashes_stay_in_the_cell() {
        let source = r"| command | detail |
| --- | --- |
| `a\\|b` | trailing\|";
        let blocks = parse_blocks(source, &AtomicBool::new(false)).unwrap();
        let [Block::Table(header, rows)] = blocks.as_slice() else {
            panic!("expected one table");
        };
        assert_eq!(header, &["command", "detail"]);
        assert_eq!(rows, &[vec![r"`a\|b`", "trailing|"]]);
    }

    #[test]
    fn gfm_escaped_pipes_reach_document_cells_and_formatted_inline_runs() {
        let source = "| f\\|oo |\n| --- |\n| b `\\|` az |\n| b **\\|** im |";
        let mut writer = Writer::new(MAX_DOCUMENT_RESPONSE);
        write_document(&mut writer, source, &AtomicBool::new(false)).unwrap();
        let document = writer.bytes;
        let mut input = crate::Input {
            bytes: &document,
            at: 0,
        };
        assert_eq!(input.u32(), Some(1));
        assert_eq!(input.u32(), Some(7));
        assert_eq!(strings(&mut input), vec!["f|oo"]);
        assert_eq!(input.u32(), Some(2));
        assert_eq!(strings(&mut input), vec!["b `|` az"]);
        assert_eq!(strings(&mut input), vec!["b **|** im"]);
        assert_eq!(input.u32(), Some(2));
        for (source, runs) in [
            (
                "b `|` az",
                [("b ", 0), ("\u{2009}|\u{2009}", 8), (" az", 0)],
            ),
            ("b **|** im", [("b ", 0), ("|", 1), (" im", 0)]),
        ] {
            assert_eq!(input.string(), Some(source));
            assert_eq!(input.u32(), Some(3));
            for (text, style) in runs {
                assert_eq!(input.string(), Some(text));
                assert_eq!(input.u32(), Some(style));
                assert_eq!(input.string(), Some(""));
            }
        }
        assert_eq!(input.at, document.len());
    }

    #[test]
    fn over_budget_document_leaves_only_its_status_and_keeps_later_documents() {
        let cancelled = AtomicBool::new(false);
        let mut writer = Writer::new(62);
        writer.u32(MAGIC).unwrap();
        writer.u32(3).unwrap();
        append_document(&mut writer, "# 中文", 2, &cancelled).unwrap();
        append_document(&mut writer, &"x".repeat(100), 1, &cancelled).unwrap();
        append_document(&mut writer, "", 0, &cancelled).unwrap();

        let mut input = crate::Input {
            bytes: &writer.bytes,
            at: 8,
        };
        assert_eq!(input.u32(), Some(0));
        assert_eq!(input.u32(), Some(26));
        assert_eq!(input.u32(), Some(1));
        assert_eq!(input.u32(), Some(1));
        assert_eq!(input.u32(), Some(1));
        assert_eq!(input.string(), Some("中文"));
        assert_eq!(input.u32(), Some(0));
        assert_eq!(input.u32(), Some(COMPATIBILITY as u32));
        assert_eq!(input.u32(), Some(0));
        assert_eq!(input.u32(), Some(8));
        assert_eq!(input.u32(), Some(0));
        assert_eq!(input.u32(), Some(0));
        assert_eq!(input.at, writer.limit);
    }

    #[test]
    fn image_markers_share_bracket_search_without_changing_ranges() {
        let text = "![example] ![outer ![inner](https://e.test/x) ![next](https://e.test/y) ![unfinished ![";
        let units: Vec<u16> = text.encode_utf16().collect();
        let bytes = runtime(3, &units, 0, false).unwrap();
        let mut input = crate::Input {
            bytes: &bytes,
            at: 0,
        };
        assert_eq!(input.u32(), Some(2));
        for (label, url) in [
            ("outer ![inner", "https://e.test/x"),
            ("next", "https://e.test/y"),
        ] {
            let marker = format!("![{label}]({url})");
            let start = text.find(&marker).unwrap();
            for field in [
                start,
                start + marker.len(),
                start + 2,
                label.len(),
                start + label.len() + 4,
                url.len(),
            ] {
                assert_eq!(input.u32(), Some(field as u32));
            }
        }
        assert_eq!(input.at, bytes.len());
    }

    #[test]
    fn incomplete_urls_and_code_spans_keep_streaming_image_offsets() {
        let prefix = format!("`a` `b`\n`![x](https://hidden)` 🚀{}", "![a](".repeat(600));
        let offset = prefix.encode_utf16().count() as u32;
        let text = format!("{prefix}![图](https://x) `![y](https://hidden)");
        let bytes = runtime(3, &text.encode_utf16().collect::<Vec<_>>(), 0, true).unwrap();
        let mut input = crate::Input {
            bytes: &bytes,
            at: 0,
        };
        for value in [1, offset, offset + 15, offset + 2, 1, offset + 5, 9] {
            assert_eq!(input.u32(), Some(value));
        }
    }

    #[test]
    fn streaming_inline_uses_utf16_slice_and_rejects_lone_surrogates() {
        let inline: Vec<u16> = "plain **bold** `code` [link](https://example.com) 😀"
            .encode_utf16()
            .collect();
        let bytes = runtime(2, &inline, 0, false).unwrap();
        let mut input = crate::Input {
            bytes: &bytes,
            at: 0,
        };
        assert_eq!(input.u32(), Some(7));
        let expected = [
            ("plain ", 0, ""),
            ("bold", 1, ""),
            (" ", 0, ""),
            ("\u{2009}code\u{2009}", 8, ""),
            (" ", 0, ""),
            ("link", 48, "https://example.com"),
            (" 😀", 0, ""),
        ];
        for (text, style, link) in expected {
            assert_eq!(input.string(), Some(text));
            assert_eq!(input.u32(), Some(style));
            assert_eq!(input.string(), Some(link));
        }
        assert_eq!(input.at, bytes.len());

        assert_eq!(runtime(2, &[0xD800], 0, false), Err(COMPATIBILITY));
        assert_eq!(runtime(2, &[0xDC00], 0, false), Err(COMPATIBILITY));
        assert_eq!(runtime(2, &[0xD83D, 0x0061], 0, false), Err(COMPATIBILITY));
        assert!(runtime(2, &[0xD83D, 0xDE00], 0, false).is_ok());
    }

    #[test]
    fn normalize_line_endings_and_fast_inline_skip_preserve_exact_semantics() {
        let lf = "hello\nworld\n";
        let borrowed = normalize_line_endings(lf);
        assert!(matches!(borrowed, Cow::Borrowed(s) if std::ptr::eq(s, lf)));

        let mixed = "a\r\nb\rc\r\n\r中文\r\n";
        assert_eq!(normalize_line_endings(mixed).as_ref(), "a\nb\nc\n\n中文\n");
        assert_eq!(normalize_line_endings("\r").as_ref(), "\n");

        // Span > POLL (1024) exercises chunked fast-skip and POLL boundaries in emit & closing.
        let prose = "abcd ".repeat(300);
        let sample = format!(
            "{prose}**bold {prose} *em* \\*lit\\*** unclosed *marker {prose} https://example.com/a"
        );
        let never = AtomicBool::new(false);
        let direct = InlineParser::new(&sample, &never).parse().unwrap();

        let mut units = Vec::new();
        let mut runs = Vec::new();
        let mut scratch = Vec::new();
        for leaf in [
            "first **a** leaf",
            &sample,
            "second `c` [l](https://x.io) 中文",
        ] {
            parse_str_inline_reusing(leaf, &never, &mut units, &mut runs, &mut scratch).unwrap();
            let expected = InlineParser::new(leaf, &never).parse().unwrap();
            assert_eq!(runs.len(), expected.len());
            for (got, exp) in runs.iter().zip(expected.iter()) {
                assert_eq!(got.text, exp.text);
                assert_eq!(got.style, exp.style);
                assert_eq!(got.link, exp.link);
            }
        }
        assert!(!direct.is_empty());

        let mut writer = Writer::new(MAX_DOCUMENT_RESPONSE);
        let doc = "Title\r\n\r\nPara 1 **bold** `x`\r\n- item **two** \\*lit\r\n";
        write_document(&mut writer, doc, &never).unwrap();
        assert!(!writer.bytes.is_empty());
    }

    #[test]
    fn single_line_blocks_fences_and_file_links_preserve_exact_semantics() {
        let never = AtomicBool::new(false);
        let md = "Single line para\n\n> single quote\n\n> multi 1\n> multi 2\n\n```rust\nfn main() {}\nlet x = 1;\n```\n\nLine A\nLine B";
        let mut progress = Progress::default();
        let blocks = parse_blocks_progress(md, &never, &mut progress).unwrap();
        assert_eq!(blocks.len(), 5);
        assert!(matches!(&blocks[0], Block::Paragraph(s) if s == "Single line para"));
        assert!(matches!(&blocks[1], Block::Quote(s) if s == "single quote"));
        assert!(matches!(&blocks[2], Block::Quote(s) if s == "multi 1\nmulti 2"));
        assert!(
            matches!(&blocks[3], Block::Code(lang, code) if lang == "rust" && code == "fn main() {}\nlet x = 1;")
        );
        assert!(matches!(&blocks[4], Block::Paragraph(s) if s == "Line A\nLine B"));
        assert!(matches!(
            &progress.tail,
            Some(Continuation::Paragraph(_, completed)) if completed == "Line A\n"
        ));

        let runs = InlineParser::new(
            "see [doc](/sdcard/a.txt) and /sdcard/中文.md and https://example.com/x",
            &never,
        )
        .parse()
        .unwrap();
        assert!(
            runs.iter()
                .any(|r| r.link.as_deref() == Some("file:/sdcard/a.txt"))
        );

        let batch_items = [
            "**bold** and `code`",
            "see [doc](/sdcard/a.txt) & https://example.com/x",
            "plain text",
        ];
        let mut req = Vec::new();
        req.extend_from_slice(&(batch_items.len() as u32).to_le_bytes());
        for s in batch_items {
            req.extend_from_slice(&(s.len() as u32).to_le_bytes());
            req.extend_from_slice(s.as_bytes());
        }
        let resp = parse_inline_batch(&req).unwrap();
        let mut inp = crate::Input { bytes: &resp, at: 0 };
        assert_eq!(inp.u32().unwrap(), batch_items.len() as u32);
        for s in batch_items {
            assert_eq!(inp.u32().unwrap(), STATUS_OK as u32);
            let run_count = inp.u32().unwrap() as usize;
            let expected = InlineParser::new(s, &never).parse().unwrap();
            assert_eq!(run_count, expected.len());
            for exp in &expected {
                assert_eq!(inp.string().unwrap(), exp.text);
                assert_eq!(inp.u32().unwrap(), exp.style);
                assert_eq!(inp.string().unwrap(), exp.link.as_deref().unwrap_or(""));
            }
        }
        assert_eq!(inp.at, resp.len());
        assert!(
            runs.iter()
                .any(|r| r.link.as_deref() == Some("file:/sdcard/中文.md"))
        );
        assert!(
            runs.iter()
                .any(|r| r.link.as_deref() == Some("https://example.com/x"))
        );

        let units: Vec<u16> = md.encode_utf16().collect();
        let stream_out = runtime(1, &units, 0, false).unwrap();
        assert!(!stream_out.is_empty());
    }
}
