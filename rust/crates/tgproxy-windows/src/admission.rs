use std::ffi::OsString;
use std::io;
use std::mem::{align_of, offset_of, size_of, size_of_val};
use std::net::{Ipv4Addr, SocketAddr, SocketAddrV4};
use std::os::windows::ffi::{OsStrExt, OsStringExt};
use std::os::windows::io::{AsRawHandle, FromRawHandle, OwnedHandle};
use std::path::{Component, Path, PathBuf, Prefix};

use windows_sys::Win32::Foundation::{ERROR_INSUFFICIENT_BUFFER, NO_ERROR, WAIT_TIMEOUT};
use windows_sys::Win32::NetworkManagement::IpHelper::{
    GetExtendedTcpTable, MIB_TCP_STATE_ESTAB, MIB_TCPROW_OWNER_PID, MIB_TCPTABLE_OWNER_PID,
    TCP_TABLE_OWNER_PID_ALL,
};
use windows_sys::Win32::Networking::WinSock::AF_INET;
use windows_sys::Win32::System::Threading::{
    OpenProcess, PROCESS_QUERY_LIMITED_INFORMATION, PROCESS_SYNCHRONIZE,
    QueryFullProcessImageNameW, WaitForSingleObject,
};

const MAX_PATH_UNITS: usize = 32_768;
const INITIAL_TCP_TABLE_BYTES: u32 = 16 * 1024;
const MAX_TCP_TABLE_BYTES: u32 = 8 * 1024 * 1024;

/// A checked full executable path for a listener on IPv4 loopback.
pub struct ClientAdmission {
    executable: PathBuf,
}

impl ClientAdmission {
    /// Validate the application selection at startup, before accepting clients.
    pub fn new(executable: &Path) -> io::Result<Self> {
        Ok(Self {
            executable: canonical_executable(executable)?,
        })
    }

    /// Check the endpoints reported by the accepted socket before reading any client data.
    /// Call this off the async engine thread, with bounded concurrent lookups.
    pub fn allows(&self, accepted_local: SocketAddr, accepted_peer: SocketAddr) -> bool {
        let (SocketAddr::V4(local), SocketAddr::V4(peer)) = (accepted_local, accepted_peer) else {
            return false;
        };
        if !local.ip().is_loopback()
            || !peer.ip().is_loopback()
            || local.port() == 0
            || peer.port() == 0
        {
            return false;
        }
        self.check(local, peer)
    }

    fn check(&self, local: SocketAddrV4, peer: SocketAddrV4) -> bool {
        let Some(pid) = tcp_owner(peer, local) else {
            return false;
        };
        let Some(process) = open_process(pid) else {
            return false;
        };
        let Some(image) = process_image(&process) else {
            return false;
        };
        let Ok(image) = canonical_executable(&image) else {
            return false;
        };
        // Compare the names returned by Windows after path resolution. Comparing user-supplied
        // strings without regard to case could conflate files in a case-sensitive directory.
        image.as_os_str() == self.executable.as_os_str()
            && tcp_owner(peer, local) == Some(pid)
            && process_alive(&process)
    }
}

fn is_drive_path(path: &Path) -> bool {
    path.is_absolute()
        && matches!(path.components().next(), Some(Component::Prefix(prefix))
            if matches!(prefix.kind(), Prefix::Disk(_) | Prefix::VerbatimDisk(_)))
}

fn canonical_executable(path: &Path) -> io::Result<PathBuf> {
    let invalid_path = || {
        io::Error::new(
            io::ErrorKind::InvalidInput,
            "expected a local executable path",
        )
    };
    if !is_drive_path(path)
        || path.as_os_str().encode_wide().take(MAX_PATH_UNITS).count() >= MAX_PATH_UNITS
    {
        return Err(invalid_path());
    }
    let path = path.canonicalize()?;
    if !is_drive_path(&path)
        || !path
            .extension()
            .is_some_and(|ext| ext.eq_ignore_ascii_case("exe"))
        || !path.is_file()
    {
        return Err(invalid_path());
    }
    Ok(path)
}

fn tcp_owner(source: SocketAddrV4, destination: SocketAddrV4) -> Option<u32> {
    let mut capacity = INITIAL_TCP_TABLE_BYTES;
    for _ in 0..4 {
        // DWORD storage supplies the alignment required by the table and every row.
        let mut table = Vec::<u32>::new();
        let words = (capacity as usize).div_ceil(size_of::<u32>());
        table.try_reserve_exact(words).ok()?;
        table.resize(words, 0);
        let storage_bytes = (words * size_of::<u32>()) as u32;
        let mut reported_bytes = storage_bytes;
        // SAFETY: the initialized, aligned allocation has the advertised writable size.
        let result = unsafe {
            GetExtendedTcpTable(
                table.as_mut_ptr().cast(),
                &mut reported_bytes,
                0,
                u32::from(AF_INET),
                TCP_TABLE_OWNER_PID_ALL,
                0,
            )
        };
        match result {
            NO_ERROR => {
                return owner_in_table(&table, reported_bytes as usize, source, destination);
            }
            ERROR_INSUFFICIENT_BUFFER
                if (storage_bytes + 1..=MAX_TCP_TABLE_BYTES).contains(&reported_bytes) =>
            {
                capacity = reported_bytes;
            }
            _ => return None,
        }
    }
    None
}

fn owner_in_table(
    table: &[u32],
    reported_bytes: usize,
    source: SocketAddrV4,
    destination: SocketAddrV4,
) -> Option<u32> {
    const ROW_OFFSET: usize = offset_of!(MIB_TCPTABLE_OWNER_PID, table);
    const ROW_SIZE: usize = size_of::<MIB_TCPROW_OWNER_PID>();
    const _: () = assert!(align_of::<MIB_TCPROW_OWNER_PID>() <= align_of::<u32>());
    const _: () = assert!(ROW_OFFSET.is_multiple_of(align_of::<MIB_TCPROW_OWNER_PID>()));

    if !(ROW_OFFSET..=size_of_val(table)).contains(&reported_bytes) {
        return None;
    }
    let row_count = *table.first()? as usize;
    if row_count > (reported_bytes - ROW_OFFSET) / ROW_SIZE {
        return None;
    }
    // SAFETY: the reported table and row count are bounded by the initialized slice.
    // Both the allocation and the SDK-provided row offset meet the rows' alignment.
    // MIB_TCPROW_OWNER_PID is a C-layout structure of DWORDs with no invalid bit patterns.
    let rows = unsafe {
        let first = table.as_ptr().cast::<u8>().add(ROW_OFFSET).cast();
        std::slice::from_raw_parts::<MIB_TCPROW_OWNER_PID>(first, row_count)
    };
    let mut matching = rows.iter().filter(|row| {
        row.dwState == MIB_TCP_STATE_ESTAB as u32
            && tcp_endpoint(row.dwLocalAddr, row.dwLocalPort) == source
            && tcp_endpoint(row.dwRemoteAddr, row.dwRemotePort) == destination
    });
    let pid = matching.next()?.dwOwningPid;
    (pid != 0 && matching.next().is_none()).then_some(pid)
}

fn tcp_endpoint(address: u32, port: u32) -> SocketAddrV4 {
    // The address and the low 16 bits of the port are in network byte order.
    SocketAddrV4::new(
        Ipv4Addr::from(address.to_ne_bytes()),
        u16::from_be(port as u16),
    )
}

fn open_process(pid: u32) -> Option<OwnedHandle> {
    // SAFETY: OpenProcess has no pointer arguments. The returned owned handle, if non-null,
    // is closed by OwnedHandle. Keeping it open binds the image and liveness tests together.
    let raw = unsafe {
        OpenProcess(
            PROCESS_QUERY_LIMITED_INFORMATION | PROCESS_SYNCHRONIZE,
            0,
            pid,
        )
    };
    if raw.is_null() {
        return None;
    }
    // SAFETY: OpenProcess succeeded and transferred ownership of the process handle.
    Some(unsafe { OwnedHandle::from_raw_handle(raw) })
}

fn process_alive(process: &OwnedHandle) -> bool {
    // SAFETY: the borrowed process handle is valid, has SYNCHRONIZE, and the wait is nonblocking.
    unsafe { WaitForSingleObject(process.as_raw_handle(), 0) == WAIT_TIMEOUT }
}

fn process_image(process: &OwnedHandle) -> Option<PathBuf> {
    let mut image = vec![0u16; MAX_PATH_UNITS];
    let mut length = image.len() as u32;
    // SAFETY: the process handle remains open and the buffers have the stated writable sizes.
    let result = unsafe {
        QueryFullProcessImageNameW(process.as_raw_handle(), 0, image.as_mut_ptr(), &mut length)
    };
    if result == 0 || length == 0 || length as usize >= image.len() {
        return None;
    }
    Some(PathBuf::from(OsString::from_wide(
        &image[..length as usize],
    )))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rejects_truncated_ambiguous_and_non_established_rows() {
        let client = SocketAddrV4::new(Ipv4Addr::LOCALHOST, 53_421);
        let listener = SocketAddrV4::new(Ipv4Addr::LOCALHOST, 1_443);
        let ip = u32::from_ne_bytes(Ipv4Addr::LOCALHOST.octets());
        let row = [
            MIB_TCP_STATE_ESTAB as u32,
            ip,
            u32::from(client.port().to_be()) | 0x1122_0000,
            ip,
            u32::from(listener.port().to_be()) | 0x3344_0000,
            123,
        ];
        let mut table = vec![1];
        table.extend(row);
        let len = size_of_val(table.as_slice());
        assert_eq!(owner_in_table(&table, len, client, listener), Some(123));
        assert_eq!(owner_in_table(&table, len, listener, client), None);
        assert_eq!(owner_in_table(&table, len - 1, client, listener), None);
        assert_eq!(owner_in_table(&table, len + 1, client, listener), None);

        table[1] = 2;
        assert_eq!(owner_in_table(&table, len, client, listener), None);
        table[1] = MIB_TCP_STATE_ESTAB as u32;
        table[6] = 0;
        assert_eq!(owner_in_table(&table, len, client, listener), None);

        table[6] = 123;
        table[0] = 2;
        table.extend(row);
        assert_eq!(
            owner_in_table(&table, size_of_val(table.as_slice()), client, listener),
            None
        );
    }
}
