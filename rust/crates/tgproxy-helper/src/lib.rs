//! Helper wire primitives and private-token relay, without deployment integration.

mod admission;
mod frame;
mod pairing;
mod registry;
mod route;
mod session;
mod wire;

pub use admission::{Admission, ConnectionPermit};
pub use frame::{FramePhase, read_frame, write_frame};
pub use pairing::{PairingCode, PairingError, PairingRequest, VerifiedPairingReply};
pub use registry::{
    HelperConfig, HelperDescriptor, LeaseBinding, LeaseClaims, RegistryError, RegistryKey,
};
pub use route::{HelperProtocol, ROUTE_PATH, Route};
pub use session::{PrivateToken, serve_private_tls};
