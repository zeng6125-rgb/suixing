//! Zero-dependency Safe Rust Thompson NFA regex engine for `grep_files(regex=true)`.
//!
//! Guarantees linear-time matching with zero catastrophic backtracking and zero per-line
//! heap allocations. Unsupported Java regex constructs (lookaround, backreferences, inline
//! flags, possessive quantifiers, Unicode properties, cased non-ASCII under ignore-case)
//! return `Err(RegexCompat)` so `file_grep.rs` cleanly returns `STATUS_COMPATIBILITY (4)`
//! and preserves 100% JVM `java.util.regex.Pattern` parity.

use crate::{
    READ_CHUNK_BYTES, check_cancelled, find_ascii_case_fold_at, is_caseless_non_ascii,
};
use std::sync::atomic::AtomicBool;

const MAX_AST_DEPTH: usize = 32;
const MAX_NFA_STATES: usize = 512;
const MAX_REPEAT_EXPAND: usize = 64;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) struct RegexCompat;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum AssertKind {
    Start,
    End,
    WordBoundary,
    NotWordBoundary,
}

#[derive(Clone, Debug)]
struct CharClass {
    /// Post-negation membership bitmap for ASCII bytes `0..128`.
    ascii: [u64; 2],
    /// Default match value for non-ASCII chars (`> 0x7F`).
    non_ascii_default: bool,
    /// Non-ASCII char ranges:
    /// - if `non_ascii_default == false`, matches iff inside one of these ranges;
    /// - if `non_ascii_default == true`, matches iff outside all of these ranges.
    non_ascii_ranges: Vec<(char, char)>,
}

impl CharClass {
    #[inline]
    fn matches_ascii(&self, byte: u8) -> bool {
        debug_assert!(byte < 128);
        let word = (byte >> 6) as usize;
        let bit = byte & 63;
        ((self.ascii[word] >> bit) & 1) != 0
    }

    #[inline]
    fn matches_char(&self, ch: char) -> bool {
        if ch.is_ascii() {
            return self.matches_ascii(ch as u8);
        }
        let in_ranges = self
            .non_ascii_ranges
            .iter()
            .any(|&(lo, hi)| ch >= lo && ch <= hi);
        if self.non_ascii_default {
            !in_ranges
        } else {
            in_ranges
        }
    }
}

const ASCII_DIGITS: [u64; 2] = build_ascii_digits();
const ASCII_WORD: [u64; 2] = build_ascii_word();
const ASCII_SPACE: [u64; 2] = build_ascii_space();

const fn build_ascii_digits() -> [u64; 2] {
    let mut lo = 0u64;
    let mut b = b'0';
    while b <= b'9' {
        lo |= 1u64 << b;
        b += 1;
    }
    [lo, 0]
}

const fn build_ascii_word() -> [u64; 2] {
    let mut lo = 0u64;
    let mut hi = 0u64;
    let mut b = 0u8;
    while b < 64 {
        if b.is_ascii_digit() {
            lo |= 1u64 << b;
        }
        b += 1;
    }
    while b < 128 {
        if b.is_ascii_alphabetic() || b == b'_' {
            hi |= 1u64 << (b - 64);
        }
        b += 1;
    }
    [lo, hi]
}

const fn build_ascii_space() -> [u64; 2] {
    let mut lo = 0u64;
    let bytes = [b' ', b'\t', b'\n', 0x0B, 0x0C, b'\r'];
    let mut i = 0;
    while i < bytes.len() {
        lo |= 1u64 << bytes[i];
        i += 1;
    }
    [lo, 0]
}

#[inline]
fn set_ascii_bit(mask: &mut [u64; 2], byte: u8) {
    debug_assert!(byte < 128);
    mask[(byte >> 6) as usize] |= 1u64 << (byte & 63);
}

#[inline]
fn is_ascii_word(byte: u8) -> bool {
    byte.is_ascii_alphanumeric() || byte == b'_'
}

#[inline]
fn is_word_char(ch: char) -> bool {
    ch.is_ascii() && is_ascii_word(ch as u8)
}

#[derive(Debug, Clone)]
enum Expr {
    Empty,
    Literal(char),
    Any,
    Class(CharClass),
    Assert(AssertKind),
    Concat(Vec<Expr>),
    Alt(Vec<Expr>),
    Repeat {
        inner: Box<Expr>,
        min: usize,
        max: Option<usize>,
    },
}

enum ClassAtom {
    Char(char),
    Shorthand {
        ascii: [u64; 2],
        all_non_ascii: bool,
    },
}

struct Parser<'a> {
    src: &'a str,
    bytes: &'a [u8],
    pos: usize,
    ignore_case: bool,
    depth: usize,
}

impl<'a> Parser<'a> {
    fn new(src: &'a str, ignore_case: bool) -> Self {
        Self {
            src,
            bytes: src.as_bytes(),
            pos: 0,
            ignore_case,
            depth: 0,
        }
    }

    #[inline]
    fn peek_byte(&self) -> Option<u8> {
        self.bytes.get(self.pos).copied()
    }

    #[inline]
    fn next_char(&mut self) -> Option<char> {
        let ch = self.src[self.pos..].chars().next()?;
        self.pos += ch.len_utf8();
        Some(ch)
    }

    fn check_case_char(&self, ch: char) -> Result<(), RegexCompat> {
        if self.ignore_case && !ch.is_ascii() && !is_caseless_non_ascii(ch) {
            return Err(RegexCompat);
        }
        Ok(())
    }

    fn parse(mut self) -> Result<Expr, RegexCompat> {
        let expr = self.parse_alt()?;
        if self.pos != self.bytes.len() {
            return Err(RegexCompat);
        }
        Ok(expr)
    }

    fn parse_alt(&mut self) -> Result<Expr, RegexCompat> {
        let mut branches = vec![self.parse_concat()?];
        while self.peek_byte() == Some(b'|') {
            self.pos += 1;
            branches.push(self.parse_concat()?);
        }
        if branches.len() == 1 {
            Ok(branches.pop().unwrap())
        } else {
            Ok(Expr::Alt(branches))
        }
    }

    fn parse_concat(&mut self) -> Result<Expr, RegexCompat> {
        let mut items = Vec::new();
        while let Some(b) = self.peek_byte() {
            if b == b')' || b == b'|' {
                break;
            }
            items.push(self.parse_quantified()?);
        }
        match items.len() {
            0 => Ok(Expr::Empty),
            1 => Ok(items.pop().unwrap()),
            _ => Ok(Expr::Concat(items)),
        }
    }

    fn parse_quantified(&mut self) -> Result<Expr, RegexCompat> {
        let atom = self.parse_atom()?;
        let Some(b) = self.peek_byte() else {
            return Ok(atom);
        };
        let (min, max) = match b {
            b'*' => {
                self.pos += 1;
                (0usize, None)
            }
            b'+' => {
                self.pos += 1;
                (1usize, None)
            }
            b'?' => {
                self.pos += 1;
                (0usize, Some(1))
            }
            b'{' => self.parse_brace_quantifier()?,
            _ => return Ok(atom),
        };
        // Reject quantifying bare assertions or unsupported possessive/stacked quantifiers.
        if matches!(atom, Expr::Assert(_)) {
            return Err(RegexCompat);
        }
        match self.peek_byte() {
            Some(b'?') => {
                // Lazy quantifier: boolean `containsMatchIn` result is identical to greedy.
                self.pos += 1;
            }
            Some(b'+') | Some(b'*') | Some(b'{') => {
                // Possessive (`*+`, `++`, `?+`, `{m,n}+`) or stacked quantifier -> fallback.
                return Err(RegexCompat);
            }
            _ => {}
        }
        // Reject another immediate quantifier modifier after lazy `?` (e.g. `a*?+`).
        if matches!(self.peek_byte(), Some(b'*' | b'+' | b'?' | b'{')) {
            return Err(RegexCompat);
        }
        Ok(Expr::Repeat {
            inner: Box::new(atom),
            min,
            max,
        })
    }

    fn parse_brace_quantifier(&mut self) -> Result<(usize, Option<usize>), RegexCompat> {
        debug_assert_eq!(self.peek_byte(), Some(b'{'));
        self.pos += 1;
        let min = self.parse_uint()?;
        match self.peek_byte() {
            Some(b'}') => {
                self.pos += 1;
                if min > MAX_REPEAT_EXPAND {
                    return Err(RegexCompat);
                }
                Ok((min, Some(min)))
            }
            Some(b',') => {
                self.pos += 1;
                if self.peek_byte() == Some(b'}') {
                    self.pos += 1;
                    if min > MAX_REPEAT_EXPAND {
                        return Err(RegexCompat);
                    }
                    Ok((min, None))
                } else {
                    let max = self.parse_uint()?;
                    if self.peek_byte() != Some(b'}') || max < min || max > MAX_REPEAT_EXPAND {
                        return Err(RegexCompat);
                    }
                    self.pos += 1;
                    Ok((min, Some(max)))
                }
            }
            _ => Err(RegexCompat),
        }
    }

    fn parse_uint(&mut self) -> Result<usize, RegexCompat> {
        let start = self.pos;
        let mut val = 0usize;
        while let Some(b) = self.peek_byte() {
            if !b.is_ascii_digit() {
                break;
            }
            val = val
                .checked_mul(10)
                .and_then(|v| v.checked_add((b - b'0') as usize))
                .ok_or(RegexCompat)?;
            self.pos += 1;
        }
        if self.pos == start {
            return Err(RegexCompat);
        }
        Ok(val)
    }

    fn parse_atom(&mut self) -> Result<Expr, RegexCompat> {
        let b = self.peek_byte().ok_or(RegexCompat)?;
        match b {
            b'^' => {
                self.pos += 1;
                Ok(Expr::Assert(AssertKind::Start))
            }
            b'$' => {
                self.pos += 1;
                Ok(Expr::Assert(AssertKind::End))
            }
            b'.' => {
                self.pos += 1;
                Ok(Expr::Any)
            }
            b'(' => {
                self.pos += 1;
                if self.depth >= MAX_AST_DEPTH {
                    return Err(RegexCompat);
                }
                if self.peek_byte() == Some(b'?') {
                    self.pos += 1;
                    // Only non-capturing `(?:...)` is supported; lookaround/flags/named groups bail.
                    if self.peek_byte() != Some(b':') {
                        return Err(RegexCompat);
                    }
                    self.pos += 1;
                }
                self.depth += 1;
                let inner = self.parse_alt()?;
                self.depth -= 1;
                if self.peek_byte() != Some(b')') {
                    return Err(RegexCompat);
                }
                self.pos += 1;
                Ok(inner)
            }
            b'[' => self.parse_class(),
            b'\\' => self.parse_escape_outside(),
            b'*' | b'+' | b'?' | b'{' | b'}' | b')' | b'|' => Err(RegexCompat),
            _ => {
                let ch = self.next_char().ok_or(RegexCompat)?;
                self.check_case_char(ch)?;
                Ok(Expr::Literal(ch))
            }
        }
    }

    fn parse_escape_outside(&mut self) -> Result<Expr, RegexCompat> {
        debug_assert_eq!(self.peek_byte(), Some(b'\\'));
        self.pos += 1;
        let ch = self.next_char().ok_or(RegexCompat)?;
        match ch {
            'b' => Ok(Expr::Assert(AssertKind::WordBoundary)),
            'B' => Ok(Expr::Assert(AssertKind::NotWordBoundary)),
            'd' => Ok(Expr::Class(CharClass {
                ascii: ASCII_DIGITS,
                non_ascii_default: false,
                non_ascii_ranges: Vec::new(),
            })),
            'D' => Ok(Expr::Class(CharClass {
                ascii: [!ASCII_DIGITS[0], !ASCII_DIGITS[1]],
                non_ascii_default: true,
                non_ascii_ranges: Vec::new(),
            })),
            'w' => Ok(Expr::Class(CharClass {
                ascii: ASCII_WORD,
                non_ascii_default: false,
                non_ascii_ranges: Vec::new(),
            })),
            'W' => Ok(Expr::Class(CharClass {
                ascii: [!ASCII_WORD[0], !ASCII_WORD[1]],
                non_ascii_default: true,
                non_ascii_ranges: Vec::new(),
            })),
            's' => Ok(Expr::Class(CharClass {
                ascii: ASCII_SPACE,
                non_ascii_default: false,
                non_ascii_ranges: Vec::new(),
            })),
            'S' => Ok(Expr::Class(CharClass {
                ascii: [!ASCII_SPACE[0], !ASCII_SPACE[1]],
                non_ascii_default: true,
                non_ascii_ranges: Vec::new(),
            })),
            't' => Ok(Expr::Literal('\t')),
            'n' => Ok(Expr::Literal('\n')),
            'r' => Ok(Expr::Literal('\r')),
            'f' => Ok(Expr::Literal('\x0C')),
            'x' => {
                let c = self.parse_hex_char(2)?;
                self.check_case_char(c)?;
                Ok(Expr::Literal(c))
            }
            'u' => {
                let c = self.parse_hex_char(4)?;
                self.check_case_char(c)?;
                Ok(Expr::Literal(c))
            }
            c if c.is_ascii_punctuation() => Ok(Expr::Literal(c)),
            _ => Err(RegexCompat),
        }
    }

    fn parse_hex_char(&mut self, digits: usize) -> Result<char, RegexCompat> {
        let mut val = 0u32;
        for _ in 0..digits {
            let b = self.peek_byte().ok_or(RegexCompat)?;
            let d = match b {
                b'0'..=b'9' => (b - b'0') as u32,
                b'a'..=b'f' => (b - b'a' + 10) as u32,
                b'A'..=b'F' => (b - b'A' + 10) as u32,
                _ => return Err(RegexCompat),
            };
            val = (val << 4) | d;
            self.pos += 1;
        }
        char::from_u32(val).ok_or(RegexCompat)
    }

    fn parse_class(&mut self) -> Result<Expr, RegexCompat> {
        debug_assert_eq!(self.peek_byte(), Some(b'['));
        self.pos += 1;
        let negated = if self.peek_byte() == Some(b'^') {
            self.pos += 1;
            true
        } else {
            false
        };

        let mut ascii_pos = [0u64; 2];
        let mut has_all_non_ascii = false;
        let mut non_ascii_pos: Vec<(char, char)> = Vec::new();
        let mut first = true;

        loop {
            let b = self.peek_byte().ok_or(RegexCompat)?;
            if b == b']' && !first {
                self.pos += 1;
                break;
            }
            first = false;
            if b == b'[' {
                // Java nested character classes (`[a-z[0-9]]` / `[a-z&&[^bc]]`) -> fallback.
                return Err(RegexCompat);
            }
            if b == b'&' && self.bytes.get(self.pos + 1) == Some(&b'&') {
                return Err(RegexCompat);
            }
            let item = self.parse_class_atom()?;
            // Range check: `<char>-<char>` when `-` is not immediately followed by `]`.
            if self.peek_byte() == Some(b'-') && self.bytes.get(self.pos + 1) != Some(&b']') {
                let ClassAtom::Char(lo) = item else {
                    return Err(RegexCompat);
                };
                self.pos += 1; // consume '-'
                if self.peek_byte() == Some(b'[') {
                    return Err(RegexCompat);
                }
                let ClassAtom::Char(hi) = self.parse_class_atom()? else {
                    return Err(RegexCompat);
                };
                if lo > hi {
                    return Err(RegexCompat);
                }
                if self.ignore_case && (!lo.is_ascii() || !hi.is_ascii()) {
                    // Non-ASCII range under ignore_case could span cased Unicode chars -> fallback.
                    return Err(RegexCompat);
                }
                self.add_range(
                    lo,
                    hi,
                    &mut ascii_pos,
                    &mut has_all_non_ascii,
                    &mut non_ascii_pos,
                );
            } else {
                match item {
                    ClassAtom::Char(ch) => {
                        self.check_case_char(ch)?;
                        self.add_char(ch, &mut ascii_pos, has_all_non_ascii, &mut non_ascii_pos);
                    }
                    ClassAtom::Shorthand {
                        ascii,
                        all_non_ascii,
                    } => {
                        ascii_pos[0] |= ascii[0];
                        ascii_pos[1] |= ascii[1];
                        if all_non_ascii {
                            has_all_non_ascii = true;
                        }
                    }
                }
            }
        }

        let class = if negated {
            if has_all_non_ascii {
                CharClass {
                    ascii: [!ascii_pos[0], !ascii_pos[1]],
                    non_ascii_default: false,
                    non_ascii_ranges: Vec::new(),
                }
            } else {
                CharClass {
                    ascii: [!ascii_pos[0], !ascii_pos[1]],
                    non_ascii_default: true,
                    non_ascii_ranges: non_ascii_pos,
                }
            }
        } else if has_all_non_ascii {
            CharClass {
                ascii: ascii_pos,
                non_ascii_default: true,
                non_ascii_ranges: Vec::new(),
            }
        } else {
            CharClass {
                ascii: ascii_pos,
                non_ascii_default: false,
                non_ascii_ranges: non_ascii_pos,
            }
        };
        Ok(Expr::Class(class))
    }

    fn parse_class_atom(&mut self) -> Result<ClassAtom, RegexCompat> {
        let b = self.peek_byte().ok_or(RegexCompat)?;
        if b != b'\\' {
            let ch = self.next_char().ok_or(RegexCompat)?;
            return Ok(ClassAtom::Char(ch));
        }
        self.pos += 1;
        let ch = self.next_char().ok_or(RegexCompat)?;
        match ch {
            'd' => Ok(ClassAtom::Shorthand {
                ascii: ASCII_DIGITS,
                all_non_ascii: false,
            }),
            'D' => Ok(ClassAtom::Shorthand {
                ascii: [!ASCII_DIGITS[0], !ASCII_DIGITS[1]],
                all_non_ascii: true,
            }),
            'w' => Ok(ClassAtom::Shorthand {
                ascii: ASCII_WORD,
                all_non_ascii: false,
            }),
            'W' => Ok(ClassAtom::Shorthand {
                ascii: [!ASCII_WORD[0], !ASCII_WORD[1]],
                all_non_ascii: true,
            }),
            's' => Ok(ClassAtom::Shorthand {
                ascii: ASCII_SPACE,
                all_non_ascii: false,
            }),
            'S' => Ok(ClassAtom::Shorthand {
                ascii: [!ASCII_SPACE[0], !ASCII_SPACE[1]],
                all_non_ascii: true,
            }),
            't' => Ok(ClassAtom::Char('\t')),
            'n' => Ok(ClassAtom::Char('\n')),
            'r' => Ok(ClassAtom::Char('\r')),
            'f' => Ok(ClassAtom::Char('\x0C')),
            'x' => Ok(ClassAtom::Char(self.parse_hex_char(2)?)),
            'u' => Ok(ClassAtom::Char(self.parse_hex_char(4)?)),
            c if c.is_ascii_punctuation() => Ok(ClassAtom::Char(c)),
            _ => Err(RegexCompat),
        }
    }

    fn add_char(
        &self,
        ch: char,
        ascii_pos: &mut [u64; 2],
        has_all_non_ascii: bool,
        non_ascii_pos: &mut Vec<(char, char)>,
    ) {
        if ch.is_ascii() {
            let b = ch as u8;
            if self.ignore_case && b.is_ascii_alphabetic() {
                set_ascii_bit(ascii_pos, b.to_ascii_lowercase());
                set_ascii_bit(ascii_pos, b.to_ascii_uppercase());
            } else {
                set_ascii_bit(ascii_pos, b);
            }
        } else if !has_all_non_ascii {
            non_ascii_pos.push((ch, ch));
        }
    }

    fn add_range(
        &self,
        lo: char,
        hi: char,
        ascii_pos: &mut [u64; 2],
        has_all_non_ascii: &mut bool,
        non_ascii_pos: &mut Vec<(char, char)>,
    ) {
        if lo.is_ascii() {
            let ascii_hi = (hi as u32).min(127) as u8;
            for b in (lo as u8)..=ascii_hi {
                if self.ignore_case && b.is_ascii_alphabetic() {
                    set_ascii_bit(ascii_pos, b.to_ascii_lowercase());
                    set_ascii_bit(ascii_pos, b.to_ascii_uppercase());
                } else {
                    set_ascii_bit(ascii_pos, b);
                }
            }
        }
        if hi > '\u{7F}' && !*has_all_non_ascii {
            let non_ascii_lo = if lo <= '\u{7F}' { '\u{80}' } else { lo };
            non_ascii_pos.push((non_ascii_lo, hi));
        }
    }
}

#[derive(Debug, Clone)]
enum Inst {
    Char(char),
    AsciiFold(u8),
    Any,
    Class(usize),
    Assert(AssertKind),
    Split(usize, usize),
    Jump(usize),
    Match,
}

struct Compiler {
    insts: Vec<Inst>,
    classes: Vec<CharClass>,
    ignore_case: bool,
    has_word_boundary: bool,
}

impl Compiler {
    fn emit(&mut self, inst: Inst) -> Result<usize, RegexCompat> {
        if self.insts.len() >= MAX_NFA_STATES {
            return Err(RegexCompat);
        }
        let pc = self.insts.len();
        self.insts.push(inst);
        Ok(pc)
    }

    fn compile_expr(&mut self, expr: &Expr) -> Result<(), RegexCompat> {
        match expr {
            Expr::Empty => Ok(()),
            Expr::Literal(ch) => {
                if self.ignore_case && ch.is_ascii_alphabetic() {
                    self.emit(Inst::AsciiFold((*ch as u8).to_ascii_lowercase()))?;
                } else {
                    self.emit(Inst::Char(*ch))?;
                }
                Ok(())
            }
            Expr::Any => {
                self.emit(Inst::Any)?;
                Ok(())
            }
            Expr::Class(class) => {
                let idx = self.classes.len();
                self.classes.push(class.clone());
                self.emit(Inst::Class(idx))?;
                Ok(())
            }
            Expr::Assert(kind) => {
                if matches!(kind, AssertKind::WordBoundary | AssertKind::NotWordBoundary) {
                    self.has_word_boundary = true;
                }
                self.emit(Inst::Assert(*kind))?;
                Ok(())
            }
            Expr::Concat(items) => {
                for item in items {
                    self.compile_expr(item)?;
                }
                Ok(())
            }
            Expr::Alt(branches) => {
                if branches.is_empty() {
                    return Ok(());
                }
                if branches.len() == 1 {
                    return self.compile_expr(&branches[0]);
                }
                let mut end_jumps = Vec::with_capacity(branches.len() - 1);
                for (i, branch) in branches.iter().enumerate() {
                    let is_last = i + 1 == branches.len();
                    if is_last {
                        self.compile_expr(branch)?;
                    } else {
                        let split_pc = self.emit(Inst::Split(0, 0))?;
                        let branch_start = self.insts.len();
                        self.compile_expr(branch)?;
                        let jump_pc = self.emit(Inst::Jump(0))?;
                        let next_branch = self.insts.len();
                        self.insts[split_pc] = Inst::Split(branch_start, next_branch);
                        end_jumps.push(jump_pc);
                    }
                }
                let end_pc = self.insts.len();
                for jump_pc in end_jumps {
                    self.insts[jump_pc] = Inst::Jump(end_pc);
                }
                Ok(())
            }
            Expr::Repeat { inner, min, max } => match *max {
                None => {
                    if *min == 0 {
                        // `inner*`
                        let split_pc = self.emit(Inst::Split(0, 0))?;
                        let body_start = self.insts.len();
                        self.compile_expr(inner)?;
                        self.emit(Inst::Jump(split_pc))?;
                        let after = self.insts.len();
                        self.insts[split_pc] = Inst::Split(body_start, after);
                    } else {
                        // `inner+` or `inner{min,}`: emit (min - 1) mandatory copies + 1 looping copy.
                        for _ in 0..(*min - 1) {
                            self.compile_expr(inner)?;
                        }
                        let loop_start = self.insts.len();
                        self.compile_expr(inner)?;
                        let split_pc = self.emit(Inst::Split(0, 0))?;
                        let after = self.insts.len();
                        self.insts[split_pc] = Inst::Split(loop_start, after);
                    }
                    Ok(())
                }
                Some(hi) => {
                    for _ in 0..*min {
                        self.compile_expr(inner)?;
                    }
                    for _ in *min..hi {
                        let split_pc = self.emit(Inst::Split(0, 0))?;
                        let body_start = self.insts.len();
                        self.compile_expr(inner)?;
                        let after = self.insts.len();
                        self.insts[split_pc] = Inst::Split(body_start, after);
                    }
                    Ok(())
                }
            },
        }
    }
}

fn is_anchored_start(expr: &Expr) -> bool {
    match expr {
        Expr::Assert(AssertKind::Start) => true,
        Expr::Concat(items) => {
            for item in items {
                match item {
                    Expr::Empty => continue,
                    Expr::Assert(AssertKind::Start) => return true,
                    Expr::Assert(_) => continue,
                    other => return is_anchored_start(other),
                }
            }
            false
        }
        Expr::Alt(branches) => !branches.is_empty() && branches.iter().all(is_anchored_start),
        Expr::Repeat { inner, min, .. } => *min >= 1 && is_anchored_start(inner),
        _ => false,
    }
}

fn extract_required_literal(expr: &Expr) -> Option<String> {
    match expr {
        Expr::Literal(ch) if *ch != '\r' && *ch != '\n' => Some(ch.to_string()),
        Expr::Concat(items) => {
            let mut best: Option<String> = None;
            let mut run = String::new();
            let flush = |run: &mut String, best: &mut Option<String>| {
                if !run.is_empty() {
                    if best.as_ref().is_none_or(|b| run.len() > b.len()) {
                        *best = Some(std::mem::take(run));
                    } else {
                        run.clear();
                    }
                }
            };
            for item in items {
                match item {
                    Expr::Literal(ch) if *ch != '\r' && *ch != '\n' => run.push(*ch),
                    _ => {
                        flush(&mut run, &mut best);
                        if let Some(sub) = extract_required_literal(item)
                            && best.as_ref().is_none_or(|b| sub.len() > b.len())
                        {
                            best = Some(sub);
                        }
                    }
                }
            }
            flush(&mut run, &mut best);
            best
        }
        Expr::Alt(branches) if branches.len() == 1 => extract_required_literal(&branches[0]),
        Expr::Repeat { inner, min, .. } if *min >= 1 => extract_required_literal(inner),
        _ => None,
    }
}

fn extract_required_ascii_bytes(expr: &Expr, ignore_case: bool) -> Option<Vec<u8>> {
    match expr {
        Expr::Literal(ch) if ch.is_ascii() && *ch != '\r' && *ch != '\n' => {
            let b = *ch as u8;
            if ignore_case && b.is_ascii_alphabetic() {
                Some(vec![b.to_ascii_lowercase(), b.to_ascii_uppercase()])
            } else {
                Some(vec![b])
            }
        }
        Expr::Concat(items) => {
            for item in items {
                match item {
                    Expr::Empty | Expr::Assert(_) => continue,
                    other => {
                        if let Some(bytes) = extract_required_ascii_bytes(other, ignore_case) {
                            return Some(bytes);
                        }
                    }
                }
            }
            None
        }
        Expr::Alt(branches) if !branches.is_empty() => {
            let mut union = Vec::with_capacity(3);
            for branch in branches {
                let set = extract_required_ascii_bytes(branch, ignore_case)?;
                for b in set {
                    if !union.contains(&b) {
                        if union.len() >= 3 {
                            return None;
                        }
                        union.push(b);
                    }
                }
            }
            if union.is_empty() { None } else { Some(union) }
        }
        Expr::Repeat { inner, min, .. } if *min >= 1 => {
            extract_required_ascii_bytes(inner, ignore_case)
        }
        _ => None,
    }
}

enum Prefilter {
    None,
    Sensitive {
        finder: memchr::memmem::Finder<'static>,
        needle_len: usize,
    },
    AsciiCaseFold {
        bytes: Vec<u8>,
        first_lo: u8,
        first_hi: u8,
    },
    AnyBytes {
        bytes: [u8; 3],
        len: u8,
    },
}

impl Prefilter {
    fn from_ast(expr: &Expr, ignore_case: bool) -> Self {
        if let Some(lit) = extract_required_literal(expr) {
            let bytes = lit.into_bytes();
            if ignore_case && bytes.iter().any(|b| b.is_ascii_alphabetic()) {
                let first_lo = bytes[0].to_ascii_lowercase();
                let first_hi = bytes[0].to_ascii_uppercase();
                return Self::AsciiCaseFold {
                    bytes,
                    first_lo,
                    first_hi,
                };
            }
            let needle_len = bytes.len();
            let finder = memchr::memmem::Finder::new(&bytes).into_owned();
            return Self::Sensitive { finder, needle_len };
        }
        if let Some(set) = extract_required_ascii_bytes(expr, ignore_case) {
            let mut bytes = [0u8; 3];
            for (i, &b) in set.iter().enumerate() {
                bytes[i] = b;
            }
            return Self::AnyBytes {
                bytes,
                len: set.len() as u8,
            };
        }
        Self::None
    }

    #[inline]
    fn has_prefilter(&self) -> bool {
        !matches!(self, Self::None)
    }

    fn find_from(
        &self,
        hay: &[u8],
        from: usize,
        cancelled: &AtomicBool,
    ) -> Result<Option<usize>, i32> {
        check_cancelled(cancelled)?;
        match self {
            Self::None => Ok(Some(from)),
            Self::Sensitive { finder, needle_len } => {
                if hay.len().saturating_sub(from) < *needle_len {
                    return Ok(None);
                }
                let overlap = needle_len.saturating_sub(1);
                let mut start = from;
                loop {
                    let end = (start + READ_CHUNK_BYTES).min(hay.len());
                    if start > from {
                        check_cancelled(cancelled)?;
                    }
                    if let Some(rel) = finder.find(&hay[start..end]) {
                        return Ok(Some(start + rel));
                    }
                    if end == hay.len() {
                        return Ok(None);
                    }
                    start = end - overlap;
                }
            }
            Self::AsciiCaseFold {
                bytes,
                first_lo,
                first_hi,
            } => {
                let needle_len = bytes.len();
                if hay.len().saturating_sub(from) < needle_len {
                    return Ok(None);
                }
                let overlap = needle_len.saturating_sub(1);
                let mut start = from;
                loop {
                    let end = (start + READ_CHUNK_BYTES).min(hay.len());
                    if start > from {
                        check_cancelled(cancelled)?;
                    }
                    if let Some(rel) =
                        find_ascii_case_fold_at(&hay[start..end], bytes, *first_lo, *first_hi)
                    {
                        return Ok(Some(start + rel));
                    }
                    if end == hay.len() {
                        return Ok(None);
                    }
                    start = end - overlap;
                }
            }
            Self::AnyBytes { bytes, len } => {
                if from >= hay.len() {
                    return Ok(None);
                }
                let mut start = from;
                loop {
                    let end = (start + READ_CHUNK_BYTES).min(hay.len());
                    if start > from {
                        check_cancelled(cancelled)?;
                    }
                    let slice = &hay[start..end];
                    let found = match *len {
                        1 => memchr::memchr(bytes[0], slice),
                        2 => memchr::memchr2(bytes[0], bytes[1], slice),
                        _ => memchr::memchr3(bytes[0], bytes[1], bytes[2], slice),
                    };
                    if let Some(rel) = found {
                        return Ok(Some(start + rel));
                    }
                    if end == hay.len() {
                        return Ok(None);
                    }
                    start = end;
                }
            }
        }
    }

    #[inline]
    fn quick_line_check(&self, line: &[u8]) -> bool {
        match self {
            Self::None => true,
            Self::Sensitive { finder, needle_len } => {
                line.len() >= *needle_len && finder.find(line).is_some()
            }
            Self::AsciiCaseFold {
                bytes,
                first_lo,
                first_hi,
            } => {
                line.len() >= bytes.len()
                    && find_ascii_case_fold_at(line, bytes, *first_lo, *first_hi).is_some()
            }
            Self::AnyBytes { bytes, len } => match *len {
                1 => memchr::memchr(bytes[0], line).is_some(),
                2 => memchr::memchr2(bytes[0], bytes[1], line).is_some(),
                _ => memchr::memchr3(bytes[0], bytes[1], bytes[2], line).is_some(),
            },
        }
    }
}

/// Reusable scratch memory for zero-allocation Thompson NFA simulation.
pub(crate) struct NfaScratch {
    curr: Vec<usize>,
    next: Vec<usize>,
    seen: Vec<u32>,
    stack: Vec<usize>,
    stamp: u32,
}

impl NfaScratch {
    pub(crate) fn new(num_states: usize) -> Self {
        Self {
            curr: Vec::with_capacity(num_states.min(64)),
            next: Vec::with_capacity(num_states.min(64)),
            seen: vec![0u32; num_states],
            stack: Vec::with_capacity(num_states.min(64)),
            stamp: 0,
        }
    }

    #[inline]
    fn next_stamp(&mut self) -> u32 {
        self.stamp = self.stamp.wrapping_add(1);
        if self.stamp == 0 {
            self.seen.fill(0);
            self.stamp = 1;
        }
        self.stamp
    }
}

pub(crate) struct GrepRegex {
    insts: Vec<Inst>,
    classes: Vec<CharClass>,
    anchored_start: bool,
    ignore_case: bool,
    has_word_boundary: bool,
    prefilter: Prefilter,
}

impl GrepRegex {
    pub(crate) fn compile(pattern: &str, ignore_case: bool) -> Result<Self, RegexCompat> {
        let ast = Parser::new(pattern, ignore_case).parse()?;
        let anchored_start = is_anchored_start(&ast);
        let prefilter = Prefilter::from_ast(&ast, ignore_case);
        let mut compiler = Compiler {
            insts: Vec::with_capacity(32),
            classes: Vec::new(),
            ignore_case,
            has_word_boundary: false,
        };
        compiler.compile_expr(&ast)?;
        compiler.emit(Inst::Match)?;
        Ok(Self {
            insts: compiler.insts,
            classes: compiler.classes,
            anchored_start,
            ignore_case,
            has_word_boundary: compiler.has_word_boundary,
            prefilter,
        })
    }

    #[inline]
    pub(crate) fn num_states(&self) -> usize {
        self.insts.len()
    }

    #[inline]
    pub(crate) fn needs_caseless_text(&self) -> bool {
        self.ignore_case
    }

    /// Android ICU and JVM `\b`/`\B` agree strictly on ASCII text; bail on non-ASCII files.
    #[inline]
    pub(crate) fn needs_ascii_text(&self) -> bool {
        self.has_word_boundary
    }

    #[inline]
    pub(crate) fn has_prefilter(&self) -> bool {
        self.prefilter.has_prefilter()
    }

    #[inline]
    pub(crate) fn prefilter_find_from(
        &self,
        hay: &[u8],
        from: usize,
        cancelled: &AtomicBool,
    ) -> Result<Option<usize>, i32> {
        self.prefilter.find_from(hay, from, cancelled)
    }

    /// Evaluates whether the regex matches anywhere inside single line `line`.
    pub(crate) fn is_match(&self, line: &str, scratch: &mut NfaScratch) -> bool {
        let bytes = line.as_bytes();
        if !self.prefilter.quick_line_check(bytes) {
            return false;
        }
        if bytes.is_ascii() {
            self.is_match_ascii(bytes, scratch)
        } else {
            self.is_match_utf8(line, scratch)
        }
    }

    #[inline]
    #[allow(clippy::too_many_arguments)]
    fn add_state(
        &self,
        start_pc: usize,
        dst: &mut Vec<usize>,
        seen: &mut [u32],
        stack: &mut Vec<usize>,
        stamp: u32,
        at_start: bool,
        at_end: bool,
        prev_word: bool,
        next_word: bool,
    ) -> bool {
        stack.clear();
        stack.push(start_pc);
        while let Some(pc) = stack.pop() {
            if seen[pc] == stamp {
                continue;
            }
            seen[pc] = stamp;
            match &self.insts[pc] {
                Inst::Match => return true,
                Inst::Jump(target) => stack.push(*target),
                Inst::Split(a, b) => {
                    stack.push(*b);
                    stack.push(*a);
                }
                Inst::Assert(kind) => {
                    let ok = match kind {
                        AssertKind::Start => at_start,
                        AssertKind::End => at_end,
                        AssertKind::WordBoundary => prev_word != next_word,
                        AssertKind::NotWordBoundary => prev_word == next_word,
                    };
                    if ok {
                        stack.push(pc + 1);
                    }
                }
                _ => dst.push(pc),
            }
        }
        false
    }

    fn is_match_ascii(&self, bytes: &[u8], scratch: &mut NfaScratch) -> bool {
        scratch.curr.clear();
        scratch.next.clear();
        let len = bytes.len();
        let mut prev_word = false;
        let mut curr_stamp = scratch.next_stamp();

        for i in 0..len {
            let b = bytes[i];
            let curr_word = is_ascii_word(b);
            if !self.anchored_start || i == 0 {
                if self.add_state(
                    0,
                    &mut scratch.curr,
                    &mut scratch.seen,
                    &mut scratch.stack,
                    curr_stamp,
                    i == 0,
                    false,
                    prev_word,
                    curr_word,
                ) {
                    return true;
                }
            }
            if scratch.curr.is_empty() {
                if self.anchored_start {
                    return false;
                }
                prev_word = curr_word;
                curr_stamp = scratch.next_stamp();
                continue;
            }

            let next_pos = i + 1;
            let next_at_end = next_pos == len;
            let next_word = if next_at_end {
                false
            } else {
                is_ascii_word(bytes[next_pos])
            };
            let next_stamp = scratch.next_stamp();
            scratch.next.clear();

            for &pc in &scratch.curr {
                let matched = match &self.insts[pc] {
                    Inst::Char(c) => c.is_ascii() && (*c as u8) == b,
                    Inst::AsciiFold(lo) => b.to_ascii_lowercase() == *lo,
                    Inst::Any => b != b'\n' && b != b'\r',
                    Inst::Class(idx) => self.classes[*idx].matches_ascii(b),
                    _ => false,
                };
                if matched
                    && self.add_state(
                        pc + 1,
                        &mut scratch.next,
                        &mut scratch.seen,
                        &mut scratch.stack,
                        next_stamp,
                        false,
                        next_at_end,
                        curr_word,
                        next_word,
                    )
                {
                    return true;
                }
            }

            std::mem::swap(&mut scratch.curr, &mut scratch.next);
            curr_stamp = next_stamp;
            prev_word = curr_word;
        }

        if !self.anchored_start || len == 0 {
            if self.add_state(
                0,
                &mut scratch.curr,
                &mut scratch.seen,
                &mut scratch.stack,
                curr_stamp,
                len == 0,
                true,
                prev_word,
                false,
            ) {
                return true;
            }
        }
        false
    }

    fn is_match_utf8(&self, line: &str, scratch: &mut NfaScratch) -> bool {
        scratch.curr.clear();
        scratch.next.clear();
        let len = line.len();
        let mut prev_word = false;
        let mut curr_stamp = scratch.next_stamp();
        let mut iter = line.char_indices().peekable();

        while let Some((i, ch)) = iter.next() {
            let curr_word = is_word_char(ch);
            if !self.anchored_start || i == 0 {
                if self.add_state(
                    0,
                    &mut scratch.curr,
                    &mut scratch.seen,
                    &mut scratch.stack,
                    curr_stamp,
                    i == 0,
                    false,
                    prev_word,
                    curr_word,
                ) {
                    return true;
                }
            }
            if scratch.curr.is_empty() {
                if self.anchored_start {
                    return false;
                }
                prev_word = curr_word;
                curr_stamp = scratch.next_stamp();
                continue;
            }

            let next_peek = iter.peek().copied();
            let next_at_end = next_peek.is_none();
            let next_word = next_peek.is_some_and(|(_, nc)| is_word_char(nc));
            let next_stamp = scratch.next_stamp();
            scratch.next.clear();

            for &pc in &scratch.curr {
                let matched = match &self.insts[pc] {
                    Inst::Char(c) => *c == ch,
                    Inst::AsciiFold(lo) => {
                        ch.is_ascii() && (ch as u8).to_ascii_lowercase() == *lo
                    }
                    Inst::Any => ch != '\n' && ch != '\r',
                    Inst::Class(idx) => self.classes[*idx].matches_char(ch),
                    _ => false,
                };
                if matched
                    && self.add_state(
                        pc + 1,
                        &mut scratch.next,
                        &mut scratch.seen,
                        &mut scratch.stack,
                        next_stamp,
                        false,
                        next_at_end,
                        curr_word,
                        next_word,
                    )
                {
                    return true;
                }
            }

            std::mem::swap(&mut scratch.curr, &mut scratch.next);
            curr_stamp = next_stamp;
            prev_word = curr_word;
        }

        if !self.anchored_start || len == 0 {
            if self.add_state(
                0,
                &mut scratch.curr,
                &mut scratch.seen,
                &mut scratch.stack,
                curr_stamp,
                len == 0,
                true,
                prev_word,
                false,
            ) {
                return true;
            }
        }
        false
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn matches(pattern: &str, line: &str, ignore_case: bool) -> bool {
        let re = GrepRegex::compile(pattern, ignore_case).expect(pattern);
        let mut scratch = NfaScratch::new(re.num_states());
        re.is_match(line, &mut scratch)
    }

    #[test]
    fn anchors_and_empty_line_semantics() {
        assert!(matches("^$", "", false));
        assert!(!matches("^$", "a", false));
        assert!(matches("^foo$", "foo", false));
        assert!(!matches("^foo$", " foo", false));
        assert!(matches("^", "", false));
        assert!(matches("$", "", false));
        assert!(matches("^foo", "foobar", false));
        assert!(!matches("^foo", "xfoo", false));
        assert!(matches("bar$", "foobar", false));
        assert!(!matches("bar$", "barx", false));
    }

    #[test]
    fn quantifiers_groups_alternation_and_prefilter() {
        assert!(matches(r"fun\s+\w+\(", "private fun searchInFiles(args)", false));
        assert!(!matches(r"fun\s+\w+\(", "funny(1)", false));
        assert!(matches(r"TODO|FIXME|HACK", "note: FIXME later", false));
        assert!(!matches(r"TODO|FIXME|HACK", "all done", false));
        assert!(matches(r"(?:foo|bar){2,3}", "xxfoobaryy", false));
        assert!(!matches(r"(?:foo|bar){2,3}", "xxfooyy", false));
        assert!(matches(r"a+?b", "aaab", false));
        assert!(matches(r"(a*)*b", "aaaaaaaaaaaaaaaaaaaaaaaaaaab", false));
        assert!(!matches(r"(a*)*b", "aaaaaaaaaaaaaaaaaaaaaaaaaaac", false));
        assert!(matches(r"a|", "zzz", false));
    }

    #[test]
    fn char_classes_shorthands_and_case_folding() {
        assert!(matches(r"[^a-z]+", "1234", false));
        assert!(!matches(r"^[^a-z]+$", "12A4", true));
        assert!(matches(r"^[^a-z]+$", "12A4", false));
        assert!(matches(r"[\d_]+", "99_1", false));
        assert!(matches(r"[^\D]+", "123", false));
        assert!(!matches(r"^[^\D]+$", "12a", false));
        assert!(matches(r"[]a]", "]", false));
        assert!(matches(r"[^]a]", "b", false));
        assert!(!matches(r"^[^]a]$", "]", false));
        assert!(matches(r"w.*d", "WORLD", true));
        assert!(!matches(r"w.*d", "WORLD", false));
        assert!(matches(r"中文\s+Key\d+", "前缀 中文  KEY42 后缀", true));
    }

    #[test]
    fn word_boundaries_on_ascii() {
        assert!(matches(r"\bfoo\b", "a foo b", false));
        assert!(matches(r"\bfoo\b", "foo", false));
        assert!(!matches(r"\bfoo\b", "foobar", false));
        assert!(!matches(r"\bfoo\b", "afoo", false));
        assert!(matches(r"\Bfoo\B", "afoob", false));
        assert!(!matches(r"\Bfoo\B", "foo", false));
        assert!(GrepRegex::compile(r"\bfoo\b", false).unwrap().needs_ascii_text());
    }

    #[test]
    fn unsupported_constructs_fall_back_cleanly() {
        for pat in [
            r"(?=foo)bar",
            r"(?!foo)bar",
            r"(?<=foo)bar",
            r"(?<!foo)bar",
            r"(?i)foo",
            r"(?<name>foo)",
            r"(a)\1",
            r"a++",
            r"\p{L}+",
            r"[a-z&&[^bc]]",
            r"a{100}",
            r"unclosed(",
            r"unclosed[abc",
        ] {
            assert!(
                GrepRegex::compile(pat, false).is_err(),
                "expected compat fallback for {pat}"
            );
        }
        assert!(GrepRegex::compile("äudit", true).is_err());
        assert!(GrepRegex::compile("äudit", false).is_ok());
    }

    #[test]
    fn prefilter_extracts_longest_required_literal() {
        let re = GrepRegex::compile(r"private\s+fun\s+searchInFiles\(", false).unwrap();
        assert!(re.has_prefilter());
        let never = AtomicBool::new(false);
        assert_eq!(
            re.prefilter_find_from(b"xxx searchInFiles( yyy", 0, &never).unwrap(),
            Some(4)
        );
        assert_eq!(
            re.prefilter_find_from(b"xxx private yyy", 0, &never).unwrap(),
            None
        );
    }

    #[test]
    fn escapes_bounded_quantifiers_empty_groups_and_utf8_edge_cases() {
        assert!(matches(r"a\.b\(c\)\[0\]\\d", r"xx a.b(c)[0]\d yy", false));
        assert!(!matches(r"a\.b", "axb", false));
        assert!(matches(r"\x41\u4E2D[\x30-\x39]{2}", "A中42", false));
        assert!(!matches(r"\x41\u4E2D[\x30-\x39]{2}", "A中4", false));
        assert!(matches(r"^a{0}b$", "b", false));
        assert!(!matches(r"^a{0}b$", "ab", false));
        assert!(matches(r"^a{0,2}$", "", false));
        assert!(matches(r"^a{0,2}$", "aa", false));
        assert!(!matches(r"^a{0,2}$", "aaa", false));
        assert!(matches(r"^(?:ab){2,}?$", "ababab", false));
        assert!(matches(r"()*", "anything", false));
        assert!(matches(r"^(|foo)$", "", false));
        assert!(matches(r"^(|foo)$", "foo", false));
        assert!(matches(r"^中文.*结束$", "中文中间123结束", false));
        assert!(matches(r"^[^中]+$", "abc文def", false));
        assert!(!matches(r"^[^中]+$", "abc中def", false));
        assert!(matches(r"(foo|bar)baz", "zzbarbaz", false));
        assert!(!matches(r"(foo|bar)baz", "zzquxbaz", false));
    }
}
