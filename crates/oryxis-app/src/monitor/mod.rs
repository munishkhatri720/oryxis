//! Agentless host monitoring (issue #83, plan J2).
//!
//! One read-only probe engine feeds the terminal sidebar's Monitor tab:
//! every metric comes from reading `/proc` and `df` over an exec channel
//! multiplexed on the tab's live SSH session, so nothing is installed on
//! the server and no extra connection is opened.
//!
//! Scope note: the global fleet view and the bottom status bar are
//! separate surfaces on the same engine, deliberately not built here (the
//! global view needs the pooled ad-hoc transports from the connection-
//! reuse work; see `plans/1.0/j2-host-monitoring.md`).
//!
//! Samples live in an in-memory ring per MACHINE (`endpoint::MonitorKey`,
//! issue #156: several vault rows routinely point at one server) and are
//! never persisted, synced or exported.

pub(crate) mod alert;
pub(crate) mod endpoint;
pub(crate) mod kill;
pub(crate) mod ring;

// The probe and its parser hold no UI and are shared with the Android app.
pub(crate) use oryxis_core::monitor::{disks, model, probe};
pub(crate) use ring::MonitorState;
