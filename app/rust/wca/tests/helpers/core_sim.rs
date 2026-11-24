//! Transactor that talks to a firmware core-sim binary (`firmware/app/core-sim`)
//! over its stdin/stdout instead of a PC/SC reader.
//!
//! Set `CORE_SIM_BIN` to the binary when recording expectations:
//!
//! ```sh
//! cd firmware && inv build.core-sim
//! cd ../app/rust
//! CORE_SIM_BIN=$PWD/../../firmware/build/core-sim/app/core-sim/core-sim-w3 \
//!   UPDATE_EXPECT=1 cargo test -p wca --all-features --test integration_test <name> \
//!   -- --test-threads 1
//! ```
//!
//! Each transactor starts its own core-sim process with an empty
//! `CORE_SIM_DATA_DIR` under the system temp directory, and removes it again
//! when dropped. The directory is kept, and its path printed, if the test
//! panics, so `stderr.log` (the firmware log) can be read.

use std::{
    env, fs,
    io::{self, Read, Write},
    path::{Path, PathBuf},
    process::{Child, ChildStdin, ChildStdout, Command, Stdio},
    sync::Mutex,
    time::{SystemTime, UNIX_EPOCH},
};

use wca::pcsc::Transactor;

/// Path to the core-sim binary to record against.
pub const CORE_SIM_BIN_ENV: &str = "CORE_SIM_BIN";

/// Frame type of a WCA APDU on core-sim's stdin/stdout. Frames are
/// `[1-byte type][4-byte big-endian length][payload]`.
const FRAME_TYPE_APDU: u8 = 0x00;

pub struct CoreSimTransactor {
    child: Child,
    io: Mutex<(ChildStdin, ChildStdout)>,
    work_dir: PathBuf,
}

impl CoreSimTransactor {
    /// Starts the binary named by `CORE_SIM_BIN`, if set.
    pub fn from_env() -> Option<io::Result<Self>> {
        env::var_os(CORE_SIM_BIN_ENV).map(|bin| Self::spawn(Path::new(&bin)))
    }

    pub fn spawn(bin: &Path) -> io::Result<Self> {
        let nanos = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap_or_default()
            .as_nanos();
        let work_dir = env::temp_dir().join(format!("wca-core-sim-{}-{nanos}", std::process::id()));
        let data_dir = work_dir.join("data");
        fs::create_dir_all(&data_dir)?;
        let stderr = fs::File::create(work_dir.join("stderr.log"))?;

        let mut child = Command::new(bin)
            .env("CORE_SIM_DATA_DIR", &data_dir)
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(stderr)
            .spawn()?;
        let stdin = child.stdin.take().expect("piped stdin");
        let stdout = child.stdout.take().expect("piped stdout");

        Ok(Self {
            child,
            io: Mutex::new((stdin, stdout)),
            work_dir,
        })
    }

    fn exchange(&self, apdu: &[u8]) -> io::Result<Vec<u8>> {
        let mut io = self
            .io
            .lock()
            .map_err(|_| io::Error::other("core-sim pipe lock poisoned"))?;
        let (stdin, stdout) = &mut *io;

        let length = u32::try_from(apdu.len())
            .map_err(|_| io::Error::new(io::ErrorKind::InvalidInput, "APDU too long"))?;
        let mut frame = Vec::with_capacity(5 + apdu.len());
        frame.push(FRAME_TYPE_APDU);
        frame.extend_from_slice(&length.to_be_bytes());
        frame.extend_from_slice(apdu);
        stdin.write_all(&frame)?;
        stdin.flush()?;

        // Skip any non-APDU frames (UI traffic); the APDU reply is the answer.
        loop {
            let mut header = [0u8; 5];
            stdout.read_exact(&mut header)?;
            let length = u32::from_be_bytes([header[1], header[2], header[3], header[4]]);
            let mut payload = vec![0u8; length as usize];
            stdout.read_exact(&mut payload)?;
            if header[0] == FRAME_TYPE_APDU {
                return Ok(payload);
            }
        }
    }
}

impl Transactor for CoreSimTransactor {
    fn transmit(&self, message: &[u8]) -> Result<Vec<u8>, pcsc::Error> {
        self.exchange(message).map_err(|error| {
            eprintln!(
                "core-sim exchange failed: {error}; log: {}",
                self.work_dir.join("stderr.log").display()
            );
            pcsc::Error::CommError
        })
    }

    fn reset(&mut self) -> Result<(), pcsc::Error> {
        Ok(())
    }
}

impl Drop for CoreSimTransactor {
    fn drop(&mut self) {
        let _ = self.child.kill();
        let _ = self.child.wait();
        if std::thread::panicking() {
            eprintln!("core-sim files kept at {}", self.work_dir.display());
        } else {
            let _ = fs::remove_dir_all(&self.work_dir);
        }
    }
}
