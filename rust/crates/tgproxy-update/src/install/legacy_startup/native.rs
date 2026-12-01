use std::ffi::OsString;
use std::io;
use std::os::windows::ffi::OsStringExt;
use std::os::windows::io::{AsRawHandle, FromRawHandle, OwnedHandle};
use std::os::windows::process::CommandExt;
use std::path::PathBuf;
use std::process::{Child, Command};
use std::ptr::{null, null_mut};
use std::thread;
use std::time::{Duration, Instant};

use windows_sys::Win32::Foundation::{
    ERROR_NO_MORE_FILES, FILETIME, HANDLE, INVALID_HANDLE_VALUE, WAIT_OBJECT_0, WAIT_TIMEOUT,
};
use windows_sys::Win32::System::Diagnostics::ToolHelp::{
    CreateToolhelp32Snapshot, TH32CS_SNAPTHREAD, THREADENTRY32, Thread32First, Thread32Next,
};
use windows_sys::Win32::System::JobObjects::{
    AssignProcessToJobObject, CreateJobObjectW, IsProcessInJob,
    JOBOBJECT_BASIC_ACCOUNTING_INFORMATION, JobObjectBasicAccountingInformation,
    QueryInformationJobObject, TerminateJobObject,
};
use windows_sys::Win32::System::Threading::{
    CREATE_NEW_PROCESS_GROUP, CREATE_SUSPENDED, DETACHED_PROCESS, GetProcessTimes, OpenProcess,
    OpenThread, PROCESS_QUERY_LIMITED_INFORMATION, PROCESS_SYNCHRONIZE, QueryFullProcessImageNameW,
    ResumeThread, THREAD_SUSPEND_RESUME, WaitForSingleObject,
};

use super::{Identity, POLL, invalid_data, timed_out};

const STOP_TIMEOUT: Duration = Duration::from_secs(10);

pub(super) struct Process {
    handle: OwnedHandle,
    pub(super) identity: Identity,
}

impl Process {
    pub(super) fn open(pid: u32) -> io::Result<Self> {
        if pid == 0 {
            return Err(invalid_data("invalid application process"));
        }
        // SAFETY: OpenProcess accepts the numeric PID and returns an owned process handle.
        let handle = owned(unsafe {
            OpenProcess(
                PROCESS_QUERY_LIMITED_INFORMATION | PROCESS_SYNCHRONIZE,
                0,
                pid,
            )
        })?;
        let identity = identity(handle.as_raw_handle(), pid)?;
        Ok(Self { handle, identity })
    }

    pub(super) fn alive(&self) -> io::Result<bool> {
        // SAFETY: the live borrowed handle has SYNCHRONIZE rights and this wait is nonblocking.
        match unsafe { WaitForSingleObject(self.handle.as_raw_handle(), 0) } {
            WAIT_OBJECT_0 => Ok(false),
            WAIT_TIMEOUT => Ok(true),
            _ => Err(io::Error::last_os_error()),
        }
    }

    pub(super) fn image(&self) -> io::Result<PathBuf> {
        let mut path = vec![0u16; 32_768];
        let mut size = path.len() as u32;
        // SAFETY: the borrowed process handle and output buffers remain live for the call.
        let result = unsafe {
            QueryFullProcessImageNameW(self.handle.as_raw_handle(), 0, path.as_mut_ptr(), &mut size)
        };
        if result == 0 {
            return Err(io::Error::last_os_error());
        }
        if size == 0 || size as usize >= path.len() {
            return Err(invalid_data("invalid application process image"));
        }
        PathBuf::from(OsString::from_wide(&path[..size as usize])).canonicalize()
    }
}

pub(super) struct JobProcess {
    child: Child,
    job: OwnedHandle,
    assigned: bool,
    start_error: Option<io::Error>,
}

impl JobProcess {
    pub(super) fn spawn(mut command: Command) -> io::Result<Self> {
        // SAFETY: an unnamed new job needs neither security attributes nor an input name.
        let job = owned(unsafe { CreateJobObjectW(null(), null()) })?;
        let child = command
            .creation_flags(CREATE_SUSPENDED | DETACHED_PROCESS | CREATE_NEW_PROCESS_GROUP)
            .spawn()?;
        let mut launch = Self {
            child,
            job,
            assigned: false,
            start_error: None,
        };
        launch.start_error = launch.attach_and_resume().err();
        // Once the process exists, retain its handle even if setup fails. The transaction
        // can then stop it, or preserve recovery files if it cannot prove shutdown.
        Ok(launch)
    }

    fn attach_and_resume(&mut self) -> io::Result<()> {
        // SAFETY: both owned handles are live. The child has been created suspended.
        if unsafe { AssignProcessToJobObject(self.job.as_raw_handle(), self.child.as_raw_handle()) }
            == 0
        {
            return Err(io::Error::last_os_error());
        }
        self.assigned = true;
        let thread = primary_thread(self.child.id())?;
        // SAFETY: the thread belongs to our suspended child and has THREAD_SUSPEND_RESUME rights.
        match unsafe { ResumeThread(thread.as_raw_handle()) } {
            1 => Ok(()),
            u32::MAX => Err(io::Error::last_os_error()),
            _ => Err(invalid_data(
                "unexpected suspension count for the update process",
            )),
        }
    }

    pub(super) fn take_start_error(&mut self) -> Option<io::Error> {
        self.start_error.take()
    }

    pub(super) fn identity(&self) -> io::Result<Identity> {
        identity(self.child.as_raw_handle(), self.child.id())
    }

    pub(super) fn contains(&self, process: &Process) -> io::Result<bool> {
        if !self.assigned {
            return Ok(false);
        }
        let mut contained = 0;
        // SAFETY: the process and job handles stay live and the output is a writable BOOL.
        if unsafe {
            IsProcessInJob(
                process.handle.as_raw_handle(),
                self.job.as_raw_handle(),
                &mut contained,
            )
        } == 0
        {
            return Err(io::Error::last_os_error());
        }
        Ok(contained != 0)
    }

    pub(super) fn active(&mut self) -> io::Result<bool> {
        if !self.assigned {
            return self.child.try_wait().map(|status| status.is_none());
        }
        let mut info = JOBOBJECT_BASIC_ACCOUNTING_INFORMATION::default();
        // SAFETY: the API sees the exact structure and its writable byte length.
        if unsafe {
            QueryInformationJobObject(
                self.job.as_raw_handle(),
                JobObjectBasicAccountingInformation,
                (&mut info as *mut JOBOBJECT_BASIC_ACCOUNTING_INFORMATION).cast(),
                size_of_val(&info) as u32,
                null_mut(),
            )
        } == 0
        {
            return Err(io::Error::last_os_error());
        }
        Ok(info.ActiveProcesses != 0)
    }

    pub(super) fn terminate(mut self) -> io::Result<()> {
        if self.active()? {
            if self.assigned {
                // SAFETY: this unnamed job owns only the application launched by this attempt.
                if unsafe { TerminateJobObject(self.job.as_raw_handle(), 1) } == 0 {
                    let error = io::Error::last_os_error();
                    if self.active()? {
                        return Err(error);
                    }
                }
            } else {
                // Assignment failed before our child was ever permitted to run.
                self.child.kill()?;
            }
        }
        let deadline = Instant::now() + STOP_TIMEOUT;
        while self.active()? {
            if Instant::now() >= deadline {
                return Err(timed_out("the unacknowledged application did not exit"));
            }
            thread::sleep(POLL);
        }
        Ok(())
    }
}

fn owned(handle: HANDLE) -> io::Result<OwnedHandle> {
    if handle.is_null() || handle == INVALID_HANDLE_VALUE {
        return Err(io::Error::last_os_error());
    }
    // SAFETY: all callers pass a fresh owned kernel handle, tested for failure above.
    Ok(unsafe { OwnedHandle::from_raw_handle(handle) })
}

fn identity(handle: HANDLE, pid: u32) -> io::Result<Identity> {
    let mut created = FILETIME::default();
    let mut exit = FILETIME::default();
    let mut kernel = FILETIME::default();
    let mut user = FILETIME::default();
    // SAFETY: the process handle is live and all four outputs point to writable FILETIMEs.
    if unsafe { GetProcessTimes(handle, &mut created, &mut exit, &mut kernel, &mut user) } == 0 {
        return Err(io::Error::last_os_error());
    }
    let windows_epoch =
        (u64::from(created.dwHighDateTime) << 32) | u64::from(created.dwLowDateTime);
    let unix_epoch = windows_epoch
        .checked_sub(116_444_736_000_000_000)
        .ok_or_else(|| invalid_data("invalid application creation time"))?;
    Ok(Identity {
        pid,
        created: unix_epoch as f64 / 10_000_000.0,
    })
}

fn primary_thread(pid: u32) -> io::Result<OwnedHandle> {
    // SAFETY: flag and PID are plain values, and the snapshot handle is owned on success.
    let snapshot = owned(unsafe { CreateToolhelp32Snapshot(TH32CS_SNAPTHREAD, 0) })?;
    let mut row = THREADENTRY32 {
        dwSize: size_of::<THREADENTRY32>() as u32,
        ..THREADENTRY32::default()
    };
    // SAFETY: initialized output matches the required C layout and dwSize.
    if unsafe { Thread32First(snapshot.as_raw_handle(), &mut row) } == 0 {
        return Err(io::Error::last_os_error());
    }
    let mut primary = None;
    loop {
        if row.th32OwnerProcessID == pid && primary.replace(row.th32ThreadID).is_some() {
            return Err(invalid_data(
                "suspended application has more than one thread",
            ));
        }
        row.dwSize = size_of::<THREADENTRY32>() as u32;
        // SAFETY: the snapshot remains open and row is the documented output structure.
        if unsafe { Thread32Next(snapshot.as_raw_handle(), &mut row) } == 0 {
            let error = io::Error::last_os_error();
            if error.raw_os_error() != Some(ERROR_NO_MORE_FILES as i32) {
                return Err(error);
            }
            break;
        }
    }
    let id = primary.ok_or_else(|| invalid_data("suspended application has no thread"))?;
    // SAFETY: OpenThread accepts the numeric thread ID and returns an owned handle on success.
    owned(unsafe { OpenThread(THREAD_SUSPEND_RESUME, 0, id) })
}
