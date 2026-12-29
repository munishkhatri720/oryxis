//! Reading a server's vitals without installing anything on it: the
//! command one poll runs over an exec channel, and the parser of what it
//! prints. Shared by the desktop's monitor and the Android app's.

pub mod disks;
pub mod model;
pub mod probe;
mod probe_bsd;
