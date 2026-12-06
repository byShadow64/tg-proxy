#![forbid(unsafe_code)]

mod admission;
#[cfg(feature = "cf-http2")]
pub mod cf_http;
mod dial;
#[cfg(feature = "websocket")]
mod dns;
#[cfg(feature = "fake-tls")]
mod fake_tls;
#[cfg(feature = "helper")]
mod helper;
mod obfuscated;
#[cfg(any(feature = "websocket", feature = "helper"))]
mod packets;
mod routes;
mod server;
#[cfg(feature = "websocket")]
mod websocket;

pub use obfuscated::{DataCenter, HandshakeError, Transport};
pub use server::{ActivitySubscription, ProxyConfig, ProxyServer, ProxyStats, Statistics};
