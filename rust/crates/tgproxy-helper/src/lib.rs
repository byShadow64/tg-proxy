//! Helper wire primitives and private-token relay, without deployment integration.

mod admission;
mod frame;
#[cfg(feature = "server")]
mod listener;
mod pairing;
mod pairing_server;
mod pairing_store;
mod quota;
mod registered;
mod registry;
mod route;
#[cfg(feature = "server")]
mod server_files;
mod session;
mod wire;

pub use admission::{Admission, ConnectionPermit, DEFAULT_RELAY_MEMORY_MIB};
pub use frame::{FramePhase, read_frame, write_frame};
#[cfg(feature = "server")]
pub use listener::{HelperListeners, ListenerKind};
pub use pairing::{PairingCode, PairingError, PairingRequest, VerifiedPairingReply};
pub use pairing_server::HelperTlsAcceptor;
pub use pairing_store::PairingStore;
pub use quota::RegisteredLimits;
pub use registered::RegisteredAccess;
pub use registry::{
    HelperConfig, HelperDescriptor, LeaseBinding, LeaseClaims, RegistryError, RegistryKey,
};
pub use route::{HelperProtocol, ROUTE_PATH, Route};
#[cfg(feature = "server")]
pub use server_files::TelegramUpstream;
pub use session::{PrivateToken, serve_configured_tls, serve_private_tls};
