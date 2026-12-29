//! Which system or provider a host runs on, as a brand: the canonical
//! slug (the file name in `resources/icons/brand/`) and its colour. Shared
//! by the desktop and the mobile app, which each draw it their own way.

/// Brand colour (RGB) for a canonical brand id. Used as the chip background.
/// Returns `None` for ids we know about but didn't pick a colour for
/// (caller should use the supplied fallback colour in that case).
pub fn brand_color(id: &str) -> Option<(u8, u8, u8)> {
    Some(match id {
        "ubuntu" => (0xE9, 0x54, 0x20),
        "debian" => (0xA8, 0x1D, 0x33),
        "archlinux" => (0x17, 0x93, 0xD1),
        "fedora" => (0x51, 0xA2, 0xDA),
        "centos" => (0x26, 0x25, 0x77),
        "redhat" => (0xEE, 0x00, 0x00),
        "alpinelinux" => (0x0D, 0x59, 0x7F),
        "rockylinux" => (0x10, 0xB9, 0x81),
        "almalinux" => (0x00, 0x00, 0x00),
        "opensuse" | "suse" => (0x73, 0xBA, 0x25),
        "freebsd" => (0xAB, 0x2B, 0x28),
        "openbsd" | "netbsd" => (0xFA, 0xDA, 0x64),
        "macos" => (0x30, 0x30, 0x30),
        "gentoo" => (0x54, 0x48, 0x7A),
        "manjaro" => (0x35, 0xBF, 0xA4),
        // Kali's brand grey-blue (#557C94) blends into dark sidebars,
        // so we bump it to the documentation blue Termius uses.
        "kalilinux" => (0x19, 0x76, 0xD2),
        "raspberrypi" => (0xA2, 0x28, 0x46),
        "nixos" => (0x52, 0x77, 0xC3),
        "deepin" => (0x00, 0x7C, 0xFF),
        "linuxmint" => (0x86, 0xBE, 0x43),
        "zorin" => (0x15, 0xA6, 0xF0),
        "popos" => (0x48, 0xB9, 0xC7),
        "elementary" => (0x64, 0xBA, 0xFF),
        "linux" => (0xFC, 0xC6, 0x24),
        "docker" => (0x24, 0x96, 0xED),
        "openwrt" => (0x00, 0xB5, 0xE2),
        "truenas" => (0x0E, 0x4E, 0xA8),
        "openmediavault" => (0x5A, 0xAF, 0xC6),
        "googlechrome" => (0x44, 0x85, 0xF4),
        "mxlinux" => (0x00, 0x69, 0x97),
        "endeavouros" => (0x7F, 0x3F, 0xBF),
        "proxmox" => (0xE5, 0x70, 0x00),
        "vmware" => (0x60, 0x70, 0x78),
        "unraid" => (0xF1, 0x52, 0x2D),
        "pfsense" => (0x21, 0x2C, 0x53),
        "opnsense" => (0xD9, 0x42, 0x22),
        "talos" => (0x36, 0x46, 0x6A),
        // Cloud / corporate
        "aws" => (0xFF, 0x99, 0x00),
        // Amazon Linux mascot bird, same orange family as AWS but kept
        // separate so the brand reads as the OS, not the cloud provider.
        "amazonlinux" => (0xF3, 0x99, 0x1D),
        // ECS shares AWS orange so the chip reads "AWS family" but
        // the glyph (the hexagonal-box logo) tells you which service.
        "ecs" => (0xFF, 0x99, 0x00),
        "windows" => (0x00, 0x78, 0xD4),
        "oracle" => (0xC7, 0x4A, 0x3D),
        "kubernetes" => (0x32, 0x6C, 0xE5),
        // Sync services: the colour their mark is drawn in (Dropbox asks
        // that its glyph is never recoloured).
        "dropbox" => (0x00, 0x61, 0xFE),
        "git" => (0xF0, 0x50, 0x32),
        _ => return None,
    })
}

/// Map any raw OS / brand id to a canonical brand slug. Strips the legacy
/// `si:` prefix that early storage formats carried over from the
/// Simple-Icons era. Returns `None` when no brand entry matches; callers
/// should fall back to the Tux glyph.
pub fn canonical_brand_id(id: &str) -> Option<&'static str> {
    let id = id.strip_prefix("si:").unwrap_or(id);
    Some(match id {
        // OS distros (canonical = filename)
        "ubuntu" => "ubuntu",
        "debian" => "debian",
        "archlinux" | "arch" => "archlinux",
        "fedora" => "fedora",
        "centos" => "centos",
        "redhat" | "rhel" => "redhat",
        "alpinelinux" | "alpine" => "alpinelinux",
        "rockylinux" | "rocky" => "rockylinux",
        "almalinux" | "alma" => "almalinux",
        "opensuse" | "opensuse-leap" | "opensuse-tumbleweed" => "opensuse",
        "suse" | "sles" | "suselinuxenterprise" => "suse",
        "freebsd" => "freebsd",
        "openbsd" => "openbsd",
        "netbsd" => "netbsd",
        "macos" | "darwin" => "macos",
        "gentoo" => "gentoo",
        "manjaro" => "manjaro",
        "kalilinux" | "kali" => "kalilinux",
        "raspberrypi" | "raspbian" | "raspberry_pi_os" => "raspberrypi",
        "nixos" => "nixos",
        "deepin" => "deepin",
        "linuxmint" | "mint" => "linuxmint",
        "zorin" | "zorinos" => "zorin",
        "popos" | "pop" | "pop_os" => "popos",
        "elementary" | "elementaryos" => "elementary",
        "linux" => "linux",
        "docker" | "docker-desktop" => "docker",
        "openwrt" => "openwrt",
        "truenas" | "freenas" => "truenas",
        "openmediavault" | "omv" => "openmediavault",
        "googlechrome" | "chrome" | "chromeos" | "chromeosflex" => "googlechrome",
        "mxlinux" => "mxlinux",
        "endeavouros" => "endeavouros",
        "proxmox" | "proxmoxve" | "pve" => "proxmox",
        "vmware" | "esxi" | "vmwareesxi" | "vsphere" => "vmware",
        "unraid" => "unraid",
        "pfsense" => "pfsense",
        "opnsense" => "opnsense",
        "talos" | "talosos" => "talos",
        // Amazon Linux distros land on the dedicated bird mascot. The
        // generic `aws` smile-arrow is reserved for cases where the
        // host is just *hosted on* AWS (EC2-bootstrapped images
        // without a detected OS, or username-only hints like
        // `ec2-user` before the silent OS probe runs).
        "amzn" | "amazonlinux" | "amazonlinux2" | "amazonlinux2023" => "amazonlinux",
        "aws" | "amazon" | "amazonec2" | "amazonwebservices"
        | "ec2-user" | "ssm-user" => "aws",
        "ecs" | "amazonecs" | "ecstask" | "ecstasks"
        | "elasticcontainerservice" => "ecs",
        "windows" | "windows10" | "windows11" | "powershell" | "pwsh"
        | "cmd" | "command_prompt" | "microsoftwindows" => "windows",
        "oracle" | "oraclelinux" | "ol" => "oracle",
        "kubernetes" | "k8s" => "kubernetes",
        _ => return None,
    })
}

/// Username inference (Termius-style: ec2-user is an AWS chip even before
/// the silent OS probe runs).
pub fn infer_from_username(username: &str) -> Option<&'static str> {
    let u = username.trim().to_ascii_lowercase();
    Some(match u.as_str() {
        "ec2-user" | "ssm-user" => "aws",
        "ubuntu" => "ubuntu",
        "debian" => "debian",
        "fedora" => "fedora",
        "centos" => "centos",
        "rocky" => "rockylinux",
        "almalinux" | "alma" => "almalinux",
        "alpine" => "alpinelinux",
        "arch" => "archlinux",
        "opensuse" | "suse" => "opensuse",
        "freebsd" => "freebsd",
        "openbsd" => "openbsd",
        "netbsd" => "netbsd",
        "kali" => "kalilinux",
        "manjaro" => "manjaro",
        "pi" => "raspberrypi",
        "core" => "alpinelinux",
        "bitnami" => "debian",
        _ => return None,
    })
}
