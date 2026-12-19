// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Async-signal-safe pseudoterminal subprocess launcher and lifecycle primitives.

use std::fmt;

/// Spawned pseudoterminal subprocess identifiers.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct PtySubprocess {
    /// Master pseudoterminal file descriptor (`O_CLOEXEC`) owned by the caller.
    pub master_fd: i32,
    /// Positive child process ID (`pid_t`).
    pub pid: i32,
}

/// Errors produced by pseudoterminal creation, resizing, or process reaping.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum PtyError {
    InvalidArgument(String),
    OpenPty(String),
    Fork(String),
    WindowSize(String),
    WaitPid(String),
    UnsupportedPlatform,
}

impl fmt::Display for PtyError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::InvalidArgument(msg) => write!(f, "invalid pty argument: {msg}"),
            Self::OpenPty(msg) => write!(f, "pty setup failed: {msg}"),
            Self::Fork(msg) => write!(f, "pty fork failed: {msg}"),
            Self::WindowSize(msg) => write!(f, "pty window resize failed: {msg}"),
            Self::WaitPid(msg) => write!(f, "waitpid failed: {msg}"),
            Self::UnsupportedPlatform => write!(f, "pty subprocesses are unsupported on this OS"),
        }
    }
}

impl std::error::Error for PtyError {}

#[cfg(unix)]
mod unix {
    use super::{PtyError, PtySubprocess};
    use std::ffi::CString;
    use std::io;

    #[cfg(target_os = "android")]
    type IoctlReq = libc::c_int;
    #[cfg(not(target_os = "android"))]
    type IoctlReq = libc::c_ulong;

    /// Closes a descriptor the parent still owns unless it is handed over.
    struct OwnedRawFd(libc::c_int);

    impl OwnedRawFd {
        fn into_raw(self) -> libc::c_int {
            let fd = self.0;
            std::mem::forget(self);
            fd
        }
    }

    impl Drop for OwnedRawFd {
        fn drop(&mut self) {
            if self.0 >= 0 {
                // SAFETY: `self.0` is an open file descriptor owned exclusively by this guard.
                unsafe {
                    libc::close(self.0);
                }
            }
        }
    }

    fn clamp_u16(v: i32) -> u16 {
        if v <= 0 {
            0
        } else if v > i32::from(u16::MAX) {
            u16::MAX
        } else {
            v as u16
        }
    }

    fn build_winsize(rows: i32, cols: i32, cell_width: i32, cell_height: i32) -> libc::winsize {
        let ws_row = clamp_u16(rows);
        let ws_col = clamp_u16(cols);
        let cw = clamp_u16(cell_width);
        let ch = clamp_u16(cell_height);
        libc::winsize {
            ws_row,
            ws_col,
            ws_xpixel: ws_col.saturating_mul(cw),
            ws_ypixel: ws_row.saturating_mul(ch),
        }
    }

    fn to_cstring(label: &str, value: &str) -> Result<CString, PtyError> {
        CString::new(value)
            .map_err(|_| PtyError::InvalidArgument(format!("{label} contains NUL byte")))
    }

    #[cfg(any(target_os = "linux", target_os = "android"))]
    fn resolve_slave_path(ptm: libc::c_int) -> Result<CString, PtyError> {
        let mut buf = [0 as libc::c_char; 128];
        // SAFETY: `ptm` is a valid PTY master fd and `buf` is a writable stack buffer.
        let rc = unsafe { libc::ptsname_r(ptm, buf.as_mut_ptr(), buf.len()) };
        if rc != 0 {
            return Err(PtyError::OpenPty(format!(
                "ptsname_r failed: {}",
                io::Error::from_raw_os_error(rc)
            )));
        }
        // SAFETY: `ptsname_r` succeeded and NUL-terminated `buf`.
        let cstr = unsafe { std::ffi::CStr::from_ptr(buf.as_ptr()) };
        Ok(cstr.to_owned())
    }

    #[cfg(all(unix, not(any(target_os = "linux", target_os = "android"))))]
    fn resolve_slave_path(ptm: libc::c_int) -> Result<CString, PtyError> {
        // SAFETY: `ptsname` is used only on non-Linux/Android Unix targets (e.g. macOS).
        let ptr = unsafe { libc::ptsname(ptm) };
        if ptr.is_null() {
            return Err(PtyError::OpenPty(format!(
                "ptsname failed: {}",
                io::Error::last_os_error()
            )));
        }
        // SAFETY: `ptr` is non-null and NUL-terminated.
        let cstr = unsafe { std::ffi::CStr::from_ptr(ptr) };
        Ok(cstr.to_owned())
    }

    /// Close all file descriptors `>= 3` inside the post-`fork` child using only async-signal-safe
    /// raw syscalls (never `opendir`/`malloc`, which can deadlock if another thread held allocator locks).
    unsafe fn close_extra_fds_async_signal_safe() {
        #[cfg(any(target_os = "linux", target_os = "android"))]
        {
            let rc = unsafe {
                libc::syscall(
                    libc::SYS_close_range,
                    3 as libc::c_uint,
                    u32::MAX as libc::c_uint,
                    0 as libc::c_uint,
                )
            };
            if rc == 0 {
                return;
            }

            let proc_fd = unsafe {
                libc::open(
                    c"/proc/self/fd".as_ptr(),
                    libc::O_RDONLY | libc::O_DIRECTORY | libc::O_CLOEXEC,
                )
            };
            if proc_fd >= 0 {
                let mut buf = [0u8; 2048];
                loop {
                    let nread = unsafe {
                        libc::syscall(libc::SYS_getdents64, proc_fd, buf.as_mut_ptr(), buf.len())
                    };
                    if nread <= 0 {
                        break;
                    }
                    let total = nread as usize;
                    let mut pos = 0usize;
                    while pos + 19 < total {
                        let reclen = u16::from_ne_bytes([buf[pos + 16], buf[pos + 17]]) as usize;
                        if reclen < 20 || pos + reclen > total {
                            break;
                        }
                        let name_bytes = &buf[pos + 19..pos + reclen];
                        let mut fd_val: i32 = 0;
                        let mut valid_num = false;
                        for &b in name_bytes {
                            if b == 0 {
                                break;
                            }
                            if b.is_ascii_digit() {
                                valid_num = true;
                                fd_val = fd_val.saturating_mul(10).saturating_add(i32::from(b - b'0'));
                            } else {
                                valid_num = false;
                                break;
                            }
                        }
                        if valid_num && fd_val > 2 && fd_val != proc_fd {
                            unsafe {
                                libc::close(fd_val);
                            }
                        }
                        pos += reclen;
                    }
                }
                unsafe {
                    libc::close(proc_fd);
                }
                return;
            }
        }

        let max_fd = unsafe { libc::sysconf(libc::_SC_OPEN_MAX) };
        let limit = if max_fd > 3 && max_fd <= 65536 {
            max_fd as libc::c_int
        } else {
            1024
        };
        let mut fd = 3;
        while fd < limit {
            unsafe {
                libc::close(fd);
            }
            fd += 1;
        }
    }

    unsafe fn write_stderr_bytes(msg: &[u8]) {
        let _ = unsafe { libc::write(2, msg.as_ptr().cast(), msg.len()) };
    }

    #[allow(clippy::too_many_arguments)]
    pub fn spawn_subprocess(
        cmd: &str,
        cwd: &str,
        args: &[String],
        env_vars: &[String],
        rows: i32,
        columns: i32,
        cell_width: i32,
        cell_height: i32,
    ) -> Result<PtySubprocess, PtyError> {
        if cmd.is_empty() {
            return Err(PtyError::InvalidArgument("cmd must not be empty".into()));
        }

        // Allocate all C strings and pointer arrays in the parent BEFORE fork() so the child
        // executes strictly async-signal-safe operations prior to execve/_exit.
        let cmd_cstr = to_cstring("cmd", cmd)?;
        let cwd_cstr = to_cstring("cwd", cwd)?;

        let mut argv_cstrs = Vec::with_capacity(args.len().max(1));
        if args.is_empty() {
            argv_cstrs.push(cmd_cstr.clone());
        } else {
            for (idx, a) in args.iter().enumerate() {
                argv_cstrs.push(to_cstring(&format!("args[{idx}]"), a)?);
            }
        }
        let mut argv_ptrs: Vec<*const libc::c_char> =
            argv_cstrs.iter().map(|s| s.as_ptr()).collect();
        argv_ptrs.push(std::ptr::null());

        let mut envp_cstrs = Vec::with_capacity(env_vars.len());
        for (idx, e) in env_vars.iter().enumerate() {
            envp_cstrs.push(to_cstring(&format!("env[{idx}]"), e)?);
        }
        let mut envp_ptrs: Vec<*const libc::c_char> =
            envp_cstrs.iter().map(|s| s.as_ptr()).collect();
        envp_ptrs.push(std::ptr::null());

        // SAFETY: opening `/dev/ptmx` with `O_RDWR | O_NOCTTY | O_CLOEXEC`.
        let raw_ptm = unsafe {
            libc::open(
                c"/dev/ptmx".as_ptr(),
                libc::O_RDWR | libc::O_NOCTTY | libc::O_CLOEXEC,
            )
        };
        if raw_ptm < 0 {
            return Err(PtyError::OpenPty(format!(
                "open(/dev/ptmx) failed: {}",
                io::Error::last_os_error()
            )));
        }
        let ptm = OwnedRawFd(raw_ptm);

        // SAFETY: `ptm.0` is a valid PTY master fd.
        if unsafe { libc::grantpt(ptm.0) != 0 || libc::unlockpt(ptm.0) != 0 } {
            return Err(PtyError::OpenPty(format!(
                "grantpt/unlockpt failed: {}",
                io::Error::last_os_error()
            )));
        }

        let slave_path = resolve_slave_path(ptm.0)?;

        // Enable UTF-8 input mode and disable XON/XOFF software flow control so Ctrl-S will not freeze output.
        // SAFETY: zero-initialized `termios` populated by `tcgetattr` on valid `ptm.0`.
        unsafe {
            let mut tios: libc::termios = std::mem::zeroed();
            if libc::tcgetattr(ptm.0, &mut tios) == 0 {
                tios.c_iflag |= libc::IUTF8;
                tios.c_iflag &= !(libc::IXON | libc::IXOFF);
                let _ = libc::tcsetattr(ptm.0, libc::TCSANOW, &tios);
            }
        }

        // The parent opens the slave and the child inherits it as its
        // terminal. The slave stays open throughout, so no first open in the
        // child resets the size set here, and the child never sets a size of
        // its own that could land after a later resize.
        // SAFETY: opening the slave path resolved above.
        let raw_pts = unsafe {
            libc::open(
                slave_path.as_ptr(),
                libc::O_RDWR | libc::O_NOCTTY | libc::O_CLOEXEC,
            )
        };
        if raw_pts < 0 {
            return Err(PtyError::OpenPty(format!(
                "open(slave) failed: {}",
                io::Error::last_os_error()
            )));
        }
        let pts = OwnedRawFd(raw_pts);
        let ws = build_winsize(rows, columns, cell_width, cell_height);
        // SAFETY: `TIOCSWINSZ` writes `winsize` on the valid PTY slave `pts.0`.
        unsafe {
            let _ = libc::ioctl(pts.0, libc::TIOCSWINSZ as IoctlReq, &ws);
        }

        // SAFETY: `fork()` duplicates the process; the child branch below performs ONLY
        // async-signal-safe syscalls and terminates unconditionally via `execve` or `_exit`.
        let pid = unsafe { libc::fork() };
        if pid < 0 {
            return Err(PtyError::Fork(io::Error::last_os_error().to_string()));
        }
        if pid > 0 {
            drop(pts);
            return Ok(PtySubprocess {
                master_fd: ptm.into_raw(),
                pid,
            });
        }

        // ---- Child process (strictly async-signal-safe; no heap allocations, no panics) ----
        unsafe {
            let mut set: libc::sigset_t = std::mem::zeroed();
            libc::sigfillset(&mut set);
            libc::sigprocmask(libc::SIG_UNBLOCK, &set, std::ptr::null_mut());

            for &sig in &[
                libc::SIGINT,
                libc::SIGQUIT,
                libc::SIGTERM,
                libc::SIGHUP,
                libc::SIGPIPE,
                libc::SIGCHLD,
                libc::SIGALRM,
            ] {
                libc::signal(sig, libc::SIG_DFL);
            }

            libc::close(ptm.0);

            if libc::setsid() < 0 {
                libc::_exit(1);
            }

            let pts = pts.0;
            let _ = libc::ioctl(pts, libc::TIOCSCTTY as IoctlReq, 0 as libc::c_int);

            if libc::dup2(pts, 0) < 0 || libc::dup2(pts, 1) < 0 || libc::dup2(pts, 2) < 0 {
                libc::_exit(1);
            }
            if pts > 2 {
                libc::close(pts);
            } else {
                // A standard descriptor the slave already occupied keeps the
                // close-on-exec flag through `dup2`; clear it.
                libc::fcntl(pts, libc::F_SETFD, 0);
            }

            close_extra_fds_async_signal_safe();

            if !cwd_cstr.as_bytes().is_empty() && libc::chdir(cwd_cstr.as_ptr()) != 0 {
                write_stderr_bytes(b"moke-pty: chdir failed\r\n");
            }

            libc::execve(cmd_cstr.as_ptr(), argv_ptrs.as_ptr(), envp_ptrs.as_ptr());
            write_stderr_bytes(b"moke-pty: execve failed\r\n");
            libc::_exit(127);
        }
    }

    pub fn set_window_size(
        fd: i32,
        rows: i32,
        columns: i32,
        cell_width: i32,
        cell_height: i32,
    ) -> Result<(), PtyError> {
        if fd < 0 {
            return Err(PtyError::InvalidArgument("fd must be non-negative".into()));
        }
        let ws = build_winsize(rows, columns, cell_width, cell_height);
        // SAFETY: `ioctl(TIOCSWINSZ)` on caller-managed PTY fd.
        let rc = unsafe { libc::ioctl(fd, libc::TIOCSWINSZ as IoctlReq, &ws) };
        if rc < 0 {
            return Err(PtyError::WindowSize(io::Error::last_os_error().to_string()));
        }
        Ok(())
    }

    pub fn wait_for(pid: i32) -> Result<i32, PtyError> {
        if pid <= 0 {
            return Err(PtyError::InvalidArgument(
                "waitpid requires a positive process id".into(),
            ));
        }
        let mut status: libc::c_int = 0;
        let waited = loop {
            // SAFETY: `waitpid` writes child termination status into `status`.
            let rc = unsafe { libc::waitpid(pid, &mut status, 0) };
            if rc < 0 && io::Error::last_os_error().raw_os_error() == Some(libc::EINTR) {
                continue;
            }
            break rc;
        };
        if waited < 0 {
            return Err(PtyError::WaitPid(io::Error::last_os_error().to_string()));
        }
        if libc::WIFEXITED(status) {
            Ok(libc::WEXITSTATUS(status))
        } else if libc::WIFSIGNALED(status) {
            Ok(-libc::WTERMSIG(status))
        } else {
            Err(PtyError::WaitPid(
                "waitpid returned a nonterminal process status".into(),
            ))
        }
    }

    pub fn close_fd(fd: i32) {
        if fd >= 0 {
            // SAFETY: caller transfers ownership of raw file descriptor `fd` to close.
            unsafe {
                libc::close(fd);
            }
        }
    }

    pub fn set_nonblocking(fd: i32) -> Result<(), PtyError> {
        // SAFETY: `fcntl` on a caller-owned descriptor only reads and updates its status flags.
        let flags = unsafe { libc::fcntl(fd, libc::F_GETFL) };
        if flags < 0
            || unsafe { libc::fcntl(fd, libc::F_SETFL, flags | libc::O_NONBLOCK) } < 0
        {
            return Err(PtyError::OpenPty(io::Error::last_os_error().to_string()));
        }
        Ok(())
    }

    pub fn wait_exited(pid: i32) -> Result<(), PtyError> {
        if pid <= 0 {
            return Err(PtyError::InvalidArgument(
                "waitid requires a positive process id".into(),
            ));
        }
        loop {
            // SAFETY: zeroed `siginfo_t` is a valid output buffer for `waitid`.
            let mut info: libc::siginfo_t = unsafe { std::mem::zeroed() };
            // SAFETY: WNOWAIT leaves the child waitable, so its process ID stays reserved.
            let rc = unsafe {
                libc::waitid(
                    libc::P_PID,
                    pid as libc::id_t,
                    &mut info,
                    libc::WEXITED | libc::WNOWAIT,
                )
            };
            if rc == 0 {
                return Ok(());
            }
            let error = io::Error::last_os_error();
            if error.raw_os_error() != Some(libc::EINTR) {
                return Err(PtyError::WaitPid(error.to_string()));
            }
        }
    }

    pub fn kill(pid: i32) {
        if pid > 0 {
            // SAFETY: the caller guarantees `pid` is its own unreaped child.
            unsafe {
                libc::kill(pid, libc::SIGKILL);
            }
        }
    }

    pub fn is_hangup(error: &io::Error) -> bool {
        error.raw_os_error() == Some(libc::EIO)
    }
}

/// Spawn a subprocess attached to a newly allocated pseudoterminal.
#[allow(clippy::too_many_arguments)]
pub fn spawn_subprocess(
    cmd: &str,
    cwd: &str,
    args: &[String],
    env_vars: &[String],
    rows: i32,
    columns: i32,
    cell_width: i32,
    cell_height: i32,
) -> Result<PtySubprocess, PtyError> {
    #[cfg(unix)]
    {
        unix::spawn_subprocess(cmd, cwd, args, env_vars, rows, columns, cell_width, cell_height)
    }
    #[cfg(not(unix))]
    {
        let _ = (cmd, cwd, args, env_vars, rows, columns, cell_width, cell_height);
        Err(PtyError::UnsupportedPlatform)
    }
}

/// Update pseudoterminal window dimensions via `TIOCSWINSZ`.
pub fn set_window_size(
    fd: i32,
    rows: i32,
    columns: i32,
    cell_width: i32,
    cell_height: i32,
) -> Result<(), PtyError> {
    #[cfg(unix)]
    {
        unix::set_window_size(fd, rows, columns, cell_width, cell_height)
    }
    #[cfg(not(unix))]
    {
        let _ = (fd, rows, columns, cell_width, cell_height);
        Err(PtyError::UnsupportedPlatform)
    }
}

/// Block until `pid` terminates; returns `>= 0` exit status or `-signal` when killed by signal.
pub fn wait_for(pid: i32) -> Result<i32, PtyError> {
    #[cfg(unix)]
    {
        unix::wait_for(pid)
    }
    #[cfg(not(unix))]
    {
        let _ = pid;
        Err(PtyError::UnsupportedPlatform)
    }
}

/// Close a raw file descriptor (`no-op` if negative).
pub fn close_fd(fd: i32) {
    #[cfg(unix)]
    {
        unix::close_fd(fd);
    }
    #[cfg(not(unix))]
    {
        let _ = fd;
    }
}

/// Make a descriptor nonblocking for readiness-driven reads and writes.
pub fn set_nonblocking(fd: i32) -> Result<(), PtyError> {
    #[cfg(unix)]
    {
        unix::set_nonblocking(fd)
    }
    #[cfg(not(unix))]
    {
        let _ = fd;
        Err(PtyError::UnsupportedPlatform)
    }
}

/// Block until `pid` has exited without reaping it, so its process ID cannot be reused yet.
pub fn wait_exited(pid: i32) -> Result<(), PtyError> {
    #[cfg(unix)]
    {
        unix::wait_exited(pid)
    }
    #[cfg(not(unix))]
    {
        let _ = pid;
        Err(PtyError::UnsupportedPlatform)
    }
}

/// Send `SIGKILL` to an unreaped child.
pub fn kill(pid: i32) {
    #[cfg(unix)]
    unix::kill(pid);
    #[cfg(not(unix))]
    let _ = pid;
}

/// Whether a master read error means every slave descriptor is closed.
pub fn is_hangup(error: &std::io::Error) -> bool {
    #[cfg(unix)]
    {
        unix::is_hangup(error)
    }
    #[cfg(not(unix))]
    {
        let _ = error;
        false
    }
}

#[cfg(all(test, unix))]
mod tests {
    use super::*;
    use std::io::{self, Read, Write};
    use std::os::fd::{AsRawFd, FromRawFd};
    use std::time::{Duration, Instant};

    /// Kill and reap the child before failing so a broken run cannot leak it.
    fn reap_and_fail(pid: i32, why: &str) -> ! {
        // SAFETY: signalling the child this test spawned.
        unsafe { libc::kill(pid, libc::SIGKILL) };
        let _ = wait_for(pid);
        panic!("{why}");
    }

    /// A child that never opens the slave leaves the master unreadable on macOS; bound the wait.
    fn read_bounded(
        file: &mut std::fs::File,
        pid: i32,
        deadline: Instant,
        buf: &mut [u8],
    ) -> io::Result<usize> {
        let mut pfd = libc::pollfd {
            fd: file.as_raw_fd(),
            events: libc::POLLIN,
            revents: 0,
        };
        loop {
            let left = deadline.saturating_duration_since(Instant::now());
            let timeout = libc::c_int::try_from(left.as_millis()).unwrap_or(libc::c_int::MAX);
            // SAFETY: one valid pollfd for the duration of the call.
            let ready = unsafe { libc::poll(&mut pfd, 1, timeout) };
            // A signal may interrupt the wait; only the deadline ends it.
            if ready < 0 && io::Error::last_os_error().kind() == io::ErrorKind::Interrupted {
                continue;
            }
            if ready <= 0 {
                reap_and_fail(pid, "timed out waiting for pty output");
            }
            match file.read(buf) {
                Err(e) if e.kind() == io::ErrorKind::Interrupted => {}
                read => return read,
            }
        }
    }

    #[test]
    fn spawns_shell_isolates_env_and_reports_exit_code() {
        // macOS resolves /tmp to /private/tmp and the child has no PWD to keep the alias.
        let cwd = std::fs::canonicalize("/tmp").expect("canonical /tmp");
        let cwd = cwd.to_str().expect("utf-8 /tmp");
        let sub = spawn_subprocess(
            "/bin/sh",
            cwd,
            &[
                "sh".into(),
                "-c".into(),
                // macOS rejects TIOCSWINSZ on the master until the slave is open, so the child
                // announces itself and then waits for the resize below.
                "printf ready; IFS= read -r _; printf '%s|%s|%s' \"$TEST_MOKE_ENV\" \"$(pwd)\" \"$(stty size)\"; exit 42"
                    .into(),
            ],
            &["TEST_MOKE_ENV=hello-rust-pty".into(), "PATH=/usr/bin:/bin".into()],
            24,
            80,
            10,
            20,
        )
        .expect("spawn /bin/sh");

        // Wrap master_fd in File; read until slave closes (EIO on Linux).
        let mut file = unsafe { std::fs::File::from_raw_fd(sub.master_fd) };
        let mut out = Vec::new();
        let mut buf = [0u8; 256];
        let deadline = Instant::now() + Duration::from_secs(10);
        while !out.windows(5).any(|w| w == b"ready") {
            match read_bounded(&mut file, sub.pid, deadline, &mut buf) {
                Ok(n) if n > 0 => out.extend_from_slice(&buf[..n]),
                other => reap_and_fail(sub.pid, &format!("child not ready ({other:?}): {out:?}")),
            }
        }
        if let Err(e) = set_window_size(sub.master_fd, 30, 100, 9, 18) {
            reap_and_fail(sub.pid, &format!("resize pty: {e}"));
        }
        if let Err(e) = file.write_all(b"\n") {
            reap_and_fail(sub.pid, &format!("release child: {e}"));
        }
        loop {
            match read_bounded(&mut file, sub.pid, deadline, &mut buf) {
                Ok(0) => break,
                Ok(n) => out.extend_from_slice(&buf[..n]),
                Err(e) if e.raw_os_error() == Some(libc::EIO) => break,
                Err(e) => reap_and_fail(sub.pid, &format!("unexpected read error: {e}")),
            }
        }
        drop(file);

        let code = wait_for(sub.pid).expect("wait_for");
        assert_eq!(code, 42);
        let text = String::from_utf8_lossy(&out);
        let expected = format!("hello-rust-pty|{cwd}|30 100");
        assert!(text.contains(&expected), "unexpected pty output: {text:?}");
    }

    #[test]
    fn reports_negative_signal_when_killed() {
        let sub = spawn_subprocess(
            "/bin/sh",
            "/tmp",
            &["sh".into(), "-c".into(), "sleep 30".into()],
            &["PATH=/usr/bin:/bin".into()],
            24,
            80,
            10,
            20,
        )
        .expect("spawn sleep");

        unsafe {
            libc::kill(sub.pid, libc::SIGKILL);
        }
        let code = wait_for(sub.pid).expect("wait_for killed child");
        close_fd(sub.master_fd);
        assert_eq!(code, -libc::SIGKILL);
    }

    #[test]
    fn a_child_starts_with_the_requested_window_size() {
        let sub = spawn_subprocess(
            "/bin/sh",
            "/tmp",
            &["sh".into(), "-c".into(), "stty size".into()],
            &["PATH=/usr/bin:/bin".into()],
            30,
            100,
            9,
            18,
        )
        .expect("spawn sh");
        let mut file = unsafe { std::fs::File::from_raw_fd(sub.master_fd) };
        let (mut out, mut buf) = (Vec::new(), [0u8; 256]);
        let deadline = Instant::now() + Duration::from_secs(10);
        loop {
            match read_bounded(&mut file, sub.pid, deadline, &mut buf) {
                Ok(0) => break,
                Ok(n) => out.extend_from_slice(&buf[..n]),
                Err(e) if e.raw_os_error() == Some(libc::EIO) => break,
                Err(e) => reap_and_fail(sub.pid, &format!("unexpected read error: {e}")),
            }
        }
        drop(file);
        assert_eq!(wait_for(sub.pid).expect("wait_for"), 0);
        assert_eq!(String::from_utf8_lossy(&out).trim(), "30 100");
    }

    #[test]
    fn a_resize_right_after_the_spawn_is_the_size_the_child_sees() {
        let sub = spawn_subprocess(
            "/bin/sh",
            "/tmp",
            &["sh".into(), "-c".into(), "IFS= read -r _; stty size".into()],
            &["PATH=/usr/bin:/bin".into()],
            30,
            100,
            9,
            18,
        )
        .expect("spawn sh");
        // The earliest point a parent can resize: before the child even ran.
        if let Err(e) = set_window_size(sub.master_fd, 40, 120, 9, 18) {
            reap_and_fail(sub.pid, &format!("resize pty: {e}"));
        }
        let mut file = unsafe { std::fs::File::from_raw_fd(sub.master_fd) };
        if let Err(e) = file.write_all(b"\n") {
            reap_and_fail(sub.pid, &format!("release child: {e}"));
        }
        let (mut out, mut buf) = (Vec::new(), [0u8; 256]);
        let deadline = Instant::now() + Duration::from_secs(10);
        loop {
            match read_bounded(&mut file, sub.pid, deadline, &mut buf) {
                Ok(0) => break,
                Ok(n) => out.extend_from_slice(&buf[..n]),
                Err(e) if e.raw_os_error() == Some(libc::EIO) => break,
                Err(e) => reap_and_fail(sub.pid, &format!("unexpected read error: {e}")),
            }
        }
        drop(file);
        assert_eq!(wait_for(sub.pid).expect("wait_for"), 0);
        let text = String::from_utf8_lossy(&out);
        assert_eq!(text.lines().last().map(str::trim), Some("40 120"), "{text:?}");
    }

    #[test]
    fn observing_an_exit_leaves_the_child_to_be_reaped_once() {
        let sub = spawn_subprocess(
            "/bin/sh",
            "/tmp",
            &["sh".into(), "-c".into(), "exit 5".into()],
            &["PATH=/usr/bin:/bin".into()],
            24,
            80,
            10,
            20,
        )
        .expect("spawn sh");
        wait_exited(sub.pid).expect("observe exit");
        wait_exited(sub.pid).expect("still waitable");
        assert_eq!(wait_for(sub.pid).expect("reap"), 5);
        assert!(wait_for(sub.pid).is_err());
        close_fd(sub.master_fd);
    }

    #[test]
    fn rejects_invalid_arguments() {
        assert!(matches!(
            spawn_subprocess("", "/tmp", &[], &[], 24, 80, 10, 20),
            Err(PtyError::InvalidArgument(_))
        ));
        assert!(matches!(
            spawn_subprocess("/bin/sh\0bad", "/tmp", &[], &[], 24, 80, 10, 20),
            Err(PtyError::InvalidArgument(_))
        ));
        assert!(matches!(
            wait_for(0),
            Err(PtyError::InvalidArgument(_))
        ));
    }
}
