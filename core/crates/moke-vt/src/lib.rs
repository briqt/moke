// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use std::ffi::{c_int, c_void};
use std::ptr;

unsafe extern "C" {
    fn ghostty_terminal_new(
        allocator: *const c_void,
        terminal: *mut *mut c_void,
        cols: u16,
        rows: u16,
    ) -> c_int;
    fn ghostty_terminal_vt_write(terminal: *mut c_void, data: *const u8, len: usize);
    fn ghostty_terminal_free(terminal: *mut c_void);
}

pub fn link_probe() -> bool {
    let mut terminal = ptr::null_mut();
    // SAFETY: The default allocator accepts null. Only a successful call transfers
    // a handle. The input outlives the write and the handle is freed exactly once.
    unsafe {
        if ghostty_terminal_new(ptr::null(), &mut terminal, 80, 24) != 0 || terminal.is_null() {
            return false;
        }
        ghostty_terminal_vt_write(terminal, b"x".as_ptr(), 1);
        ghostty_terminal_free(terminal);
    }
    true
}
