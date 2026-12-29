//! A server's vitals: the desktop monitor's probe over a connection of
//! its own. The app asks for a sample whenever it wants one.

use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use oryxis_core::monitor::{disks::select_disks, model::RawSnapshot, probe};
use oryxis_ssh::{MonitorConn, SshError};

use crate::vault::parse_id;
use crate::{dial, prompts, ConnectPrompts, MobileError, MobileVault};

/// CHOSEN: a link that takes longer to open a channel is as good as lost.
const OPEN_TIMEOUT: Duration = Duration::from_secs(10);
/// CHOSEN: `df` waits on a network drive that is gone.
const PROBE_TIMEOUT: Duration = Duration::from_secs(15);
/// CHOSEN: more than a phone's screen shows; the server says how many.
const MAX_DISKS: usize = 32;
const MAX_GPUS: usize = 8;
const MAX_NAME: usize = 120;

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct Space {
    pub used: u64,
    pub total: u64,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct Load {
    pub one: f32,
    pub five: f32,
    pub fifteen: f32,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct Disk {
    pub mount: String,
    pub space: Space,
}

/// Bytes per second.
#[derive(Debug, Clone, uniffi::Record)]
pub struct Network {
    pub received: u64,
    pub sent: u64,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct Gpu {
    pub name: Option<String>,
    pub percent: f32,
    pub memory: Option<Space>,
    pub celsius: Option<i32>,
}

/// One look at a server. What it does not tell is `None`, or empty.
#[derive(Debug, Clone, uniffi::Record)]
pub struct Vitals {
    /// Over the time since the sample before, so the first has none.
    pub cpu_percent: Option<f32>,
    pub memory: Option<Space>,
    pub swap: Option<Space>,
    pub load: Option<Load>,
    /// Like the processor's, `None` in the first sample.
    pub network: Option<Network>,
    pub disks: Vec<Disk>,
    pub gpus: Vec<Gpu>,
    pub uptime_seconds: Option<u64>,
}

/// The connection behind a monitoring screen.
#[derive(uniffi::Object)]
pub struct HostMonitor {
    connection: MonitorConn,
    /// The disks this host was told to show, on a desktop.
    disks: Option<Vec<String>>,
    before: Mutex<Option<RawSnapshot>>,
}

/// The server words these.
fn name(text: &str) -> String {
    text.chars().filter(|c| !c.is_control()).take(MAX_NAME).collect()
}

fn percent(value: f32) -> f32 {
    if value.is_finite() { value.clamp(0.0, 100.0) } else { 0.0 }
}

impl HostMonitor {
    fn read(&self, output: &str) -> Vitals {
        let mut before = self.before.lock().unwrap_or_else(|p| p.into_inner());
        let (sample, now) = probe::parse_linux(output, *before, Instant::now());
        *before = Some(now);
        let counted = now.net_rx != 0 || now.net_tx != 0;
        Vitals {
            cpu_percent: sample.cpu.map(|c| percent(c.pct)),
            memory: sample.mem.map(|m| Space { used: m.used, total: m.total }),
            swap: sample.mem.filter(|m| m.swap_total > 0).map(|m| Space { used: m.swap_used, total: m.swap_total }),
            load: sample.load.map(|l| Load { one: l.one, five: l.five, fifteen: l.fifteen }),
            // A server without counters reads as one that never sent a byte.
            network: sample.net.filter(|_| counted).map(|n| Network { received: n.rx_bps, sent: n.tx_bps }),
            disks: select_disks(self.disks.as_deref(), sample.disks)
                .into_iter()
                .take(MAX_DISKS)
                .map(|d| Disk { mount: name(&d.mount), space: Space { used: d.used, total: d.total } })
                .collect(),
            gpus: sample
                .gpus
                .into_iter()
                .take(MAX_GPUS)
                .map(|g| Gpu {
                    name: g.name.as_deref().map(name),
                    percent: percent(g.util_pct),
                    memory: g.mem_used.zip(g.mem_total).map(|(used, total)| Space { used, total }),
                    celsius: g.temp_c,
                })
                .collect(),
            uptime_seconds: sample.uptime_secs,
        }
    }
}

#[uniffi::export(async_runtime = "tokio")]
impl HostMonitor {
    pub async fn sample(&self) -> Result<Vitals, MobileError> {
        // The listening ports are not shown, so not asked for.
        let command = probe::linux_probe_command_vitals();
        let ran = self.connection.exec_capture(&command, None, OPEN_TIMEOUT, PROBE_TIMEOUT, None).await;
        match ran {
            Ok(ran) => Ok(self.read(&ran.stdout)),
            Err(SshError::ExecTimeout(_)) => {
                Err(MobileError::Connection("The server took too long to tell how it is doing".into()))
            }
            Err(e) => Err(e.into()),
        }
    }

    /// Not `close`: Kotlin's own `close()` frees the object.
    pub async fn disconnect(&self) {
        self.connection.disconnect().await;
    }
}

#[uniffi::export(async_runtime = "tokio")]
impl MobileVault {
    pub async fn monitor(
        &self,
        host_id: String,
        prompts: Arc<dyn ConnectPrompts>,
    ) -> Result<Arc<HostMonitor>, MobileError> {
        let plan = dial::plan(&*self.unlocked()?, parse_id(&host_id)?)?;
        let engine = prompts::attach(plan.engine.clone(), self.shared_store(), prompts, &plan.conn.label);
        let connection =
            engine.connect_monitor(&plan.conn, plan.password(), plan.key(), plan.resolver.as_ref()).await?;
        Ok(Arc::new(HostMonitor { connection, disks: plan.conn.monitor_disks, before: Mutex::default() }))
    }
}
