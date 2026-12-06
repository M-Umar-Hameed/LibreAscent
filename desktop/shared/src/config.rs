use serde::{Deserialize, Serialize};
use std::path::PathBuf;

/// Windows Firewall display names for the plaintext :53 DNS bypass seal. These
/// two rules are added whenever DNS enforcement is active and are the canonical
/// marker the desktop UI reads to report "Bypass guard" status. Single source of
/// truth so the service (creates them) and the UI (checks them) cannot drift.
pub const DNS_BYPASS_SEAL_RULE_NAMES: [&str; 2] = [
    "LibreAscent Block Plaintext DNS UDP",
    "LibreAscent Block Plaintext DNS TCP",
];

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum ControlMode {
    Flexible,
    Locked,
    Hardcore,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum FrictionMode {
    Timer,
    Clicks,
    TimeBased,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct FrictionConfig {
    pub countdown_seconds: u32,
    pub click_count: u32,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct ActiveFriction {
    pub countdown_seconds: u32,
    pub click_count: u32,
    pub locked: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct FrictionWindow {
    pub enabled: bool,
    pub start_hour: u32,
    pub end_hour: u32,
    pub countdown_seconds: u32,
    pub click_count: u32,
}

impl FrictionWindow {
    // Wrap-around aware: start<end is same-day; start>end spans midnight.
    // Zero-length (start==end) never matches.
    pub fn contains(&self, hour: u32) -> bool {
        if !self.enabled || self.start_hour == self.end_hour {
            return false;
        }
        if self.start_hour < self.end_hour {
            hour >= self.start_hour && hour < self.end_hour
        } else {
            hour >= self.start_hour || hour < self.end_hour
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct BlocklistSource {
    pub id: String,
    pub name: String,
    pub url: String,
    pub format: String,
    pub enabled: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DesktopConfig {
    pub schema_version: u32,
    pub adult_blocking_enabled: bool,
    pub sources: Vec<BlocklistSource>,
    pub included_domains: Vec<String>,
    pub excluded_domains: Vec<String>,
    pub keywords: Vec<String>,
    pub blocked_apps: Vec<BlockedAppRule>,
    pub control_mode: ControlMode,
    pub friction: FrictionConfig,
    #[serde(default = "default_friction_window")]
    pub friction_window: FrictionWindow,
    #[serde(default = "default_friction_mode")]
    pub friction_mode: FrictionMode,
    #[serde(default = "default_allowed_browser_extensions")]
    pub allowed_browser_extensions: Vec<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct BlockedAppRule {
    pub name: String,
    pub executable: String,
    pub full_path: Option<String>,
}

pub fn default_friction_window() -> FrictionWindow {
    FrictionWindow {
        enabled: false,
        start_hour: 20,
        end_hour: 6,
        countdown_seconds: 120,
        click_count: 100,
    }
}

pub fn default_friction_mode() -> FrictionMode {
    FrictionMode::Timer
}

/// Add-on ids LibreWolf may still install while every other add-on is blocked.
/// None of these can set a proxy, so the VPN add-on seal still holds.
pub fn default_allowed_browser_extensions() -> Vec<String> {
    [
        "uBlock0@raymondhill.net",
        "jid1-ZAdIEUB7XOzOJw@jetpack",
        "jid1-MnnxcxisBPnSXQ@jetpack",
        "{99c277af-d778-4a0b-9faa-b1d8165f0a55}",
        "enhancerforyoutube@maximerf.addons.mozilla.org",
        "{c3c10168-4186-445c-9c5b-63f12b8e2c87}",
        "languagetool-webextension@languagetool.org",
        "CanvasBlocker@kkapsner.de",
        "{8bac35b3-1fe1-481a-b4c0-d1f0d683ab96}",
        "addon@darkreader.org",
        "{a453e19c-a1cd-4df0-9dfc-1a3b233cf19b}",
        "{2e5ff8c8-32fe-46d0-9fc8-6b8986621f3c}",
        "extension@one-tab.com",
        "jid1-93WyvpgvxzGATw@jetpack",
        "{22b0eca1-8c02-4c0d-a5d7-6604ddd9836e}",
        "private-relay@firefox.com",
        "webextension@metamask.io",
    ]
    .iter()
    .map(|id| id.to_string())
    .collect()
}

pub fn default_config() -> DesktopConfig {
    DesktopConfig {
        schema_version: 1,
        adult_blocking_enabled: true,
        sources: vec![
            BlocklistSource {
                id: "steven-black-porn".to_string(),
                name: "StevenBlack (Porn)".to_string(),
                url: "https://raw.githubusercontent.com/StevenBlack/hosts/master/alternates/porn-only/hosts".to_string(),
                format: "hosts".to_string(),
                enabled: true,
            },
            BlocklistSource {
                id: "oisd-nsfw".to_string(),
                name: "oisd nsfw (Porn)".to_string(),
                url: "https://nsfw.oisd.nl/domainswild2".to_string(),
                format: "domains".to_string(),
                enabled: true,
            },
        ],
        included_domains: Vec::new(),
        excluded_domains: Vec::new(),
        keywords: Vec::new(),
        blocked_apps: Vec::new(),
        control_mode: ControlMode::Flexible,
        friction: FrictionConfig {
            countdown_seconds: 60,
            click_count: 50,
        },
        friction_window: default_friction_window(),
        friction_mode: default_friction_mode(),
        allowed_browser_extensions: default_allowed_browser_extensions(),
    }
}

pub fn default_config_path() -> PathBuf {
    if let Ok(program_data) = std::env::var("PROGRAMDATA") {
        return PathBuf::from(program_data).join("LibreAscent").join("config.json");
    }

    PathBuf::from("LibreAscent").join("config.json")
}

pub fn load_or_create(path: &std::path::Path) -> serde_json::Result<DesktopConfig> {
    if path.exists() {
        if let Ok(text) = std::fs::read_to_string(path) {
            if let Ok(config) = serde_json::from_str(&text) {
                return Ok(config);
            }
        }
    }

    let config = default_config();
    let _ = save(path, &config);
    Ok(config)
}

pub fn save(path: &std::path::Path, config: &DesktopConfig) -> serde_json::Result<()> {
    if let Some(parent) = path.parent() {
        let _ = std::fs::create_dir_all(parent);
    }

    let text = serde_json::to_string_pretty(config)?;
    let _ = std::fs::write(path, text);
    Ok(())
}

/// Hostnames browsers use to reach a DoH resolver. Blocking these stops a
/// browser bootstrapping DoH by name, as a second layer behind the policy keys
/// in the service's browser_policy module. It is not sufficient alone, since
/// browsers ship hardcoded bootstrap IPs, which is why the policy exists.
///
/// The proxy's own upstream is unaffected: it dials Quad9 at 9.9.9.9:853 by IP
/// and never resolves these names.
pub const DOH_BOOTSTRAP_HOSTS: [&str; 17] = [
    "mozilla.cloudflare-dns.com",
    "chrome.cloudflare-dns.com",
    "cloudflare-dns.com",
    "one.one.one.one",
    "dns.google",
    "dns64.dns.google",
    "dns.quad9.net",
    "dns10.quad9.net",
    "dns11.quad9.net",
    "doh.opendns.com",
    "dns.adguard.com",
    "dns.adguard-dns.com",
    "doh.cleanbrowsing.org",
    "dns.nextdns.io",
    "doh.dns.sb",
    "doh.pub",
    // Not a resolver. Firefox looks this up before enabling its DoH rollout and
    // turns DoH off entirely when the answer is NXDOMAIN.
    "use-application-dns.net",
];

/// Media CDNs. X and Reddit play video inline with no reels URL, so refusing
/// the hosts stops it in every browser, with or without the blocker extension.
/// Reddit's page, API and telemetry hosts stay open so the site itself loads.
const MEDIA_HOSTS: [&str; 8] = [
    "video.twimg.com",
    "v.redd.it",
    "packaged-media.redd.it",
    "i.redd.it",
    "preview.redd.it",
    "external-preview.redd.it",
    "a.thumbs.redditmedia.com",
    "b.thumbs.redditmedia.com",
];

pub fn load_blocklist(config_path: &std::path::Path) -> crate::blocklist::DomainBlocklist {
    let config = load_or_create(config_path).unwrap_or_else(|_| default_config());
    let mut blocklist = crate::blocklist::DomainBlocklist::new(config.included_domains, config.excluded_domains);
    blocklist.extend_keywords(config.keywords);
    blocklist.extend_blocked(DOH_BOOTSTRAP_HOSTS.iter().map(|host| host.to_string()));
    blocklist.extend_blocked(MEDIA_HOSTS.iter().map(|host| host.to_string()));

    let cached_path = config_path.parent().unwrap().join("blocklist.txt");
    if cached_path.exists() {
        if let Ok(content) = std::fs::read_to_string(&cached_path) {
            blocklist.extend_blocked(
                content
                    .lines()
                    .filter(|line| crate::blocklist::normalize_domain(line).map_or(true, |d| !exempt_from_lists(&d)))
                    .map(|s| s.to_string()),
            );
        }
    }

    blocklist
}

/// Reddit shows "We had a server error" with the adult lists' Reddit
/// subdomains refused, so those lists only keep its NSFW hosts.
const LIST_EXEMPT_DOMAINS: [&str; 4] = ["reddit.com", "redd.it", "redditstatic.com", "redditmedia.com"];

fn exempt_from_lists(domain: &str) -> bool {
    !domain.contains("nsfw")
        && LIST_EXEMPT_DOMAINS
            .iter()
            .any(|d| domain == *d || domain.ends_with(&format!(".{d}")))
}

impl DesktopConfig {
    pub fn requires_friction(&self) -> bool {
        self.control_mode != ControlMode::Flexible
    }

    pub fn can_modify_rules(&self) -> bool {
        self.control_mode == ControlMode::Flexible
    }

    // ponytail: config.json is hand-editable; clamp so UI steppers and manual
    // edits can't set friction weaker than the floor. Bounds mirror Settings.tsx.
    pub fn clamp_friction(&mut self) {
        self.friction.countdown_seconds = self.friction.countdown_seconds.clamp(5, 3600);
        self.friction.click_count = self.friction.click_count.clamp(1, 999);
        self.friction_window.countdown_seconds =
            self.friction_window.countdown_seconds.clamp(5, 3600);
        self.friction_window.click_count = self.friction_window.click_count.clamp(1, 999);
        self.friction_window.start_hour = self.friction_window.start_hour.min(23);
        self.friction_window.end_hour = self.friction_window.end_hour.min(23);
    }

    // Which friction is live for a given local hour (0..=23), per the selected
    // mode. Timer = countdown only; Clicks = clicks only; TimeBased = a pure
    // time lock: fully locked (no bypass) inside the window, free outside.
    // start_hour == end_hour locks the full 24 hours.
    pub fn active_friction(&self, hour: u32) -> ActiveFriction {
        match self.friction_mode {
            FrictionMode::Timer => ActiveFriction {
                countdown_seconds: self.friction.countdown_seconds,
                click_count: 0,
                locked: false,
            },
            FrictionMode::Clicks => ActiveFriction {
                countdown_seconds: 0,
                click_count: self.friction.click_count,
                locked: false,
            },
            FrictionMode::TimeBased => {
                let w = &self.friction_window;
                let locked = if w.start_hour == w.end_hour {
                    true
                } else if w.start_hour < w.end_hour {
                    hour >= w.start_hour && hour < w.end_hour
                } else {
                    hour >= w.start_hour || hour < w.end_hour
                };
                ActiveFriction {
                    countdown_seconds: 0,
                    click_count: 0,
                    locked,
                }
            }
        }
    }

    pub fn tamper_log_path(&self) -> PathBuf {
        default_config_path().parent().unwrap().join("tamper.log")
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn default_config_uses_schema_version_one() {
        let config = default_config();

        assert_eq!(config.schema_version, 1);
        assert!(config.adult_blocking_enabled);
        assert_eq!(config.control_mode, ControlMode::Flexible);
        assert_eq!(config.friction.countdown_seconds, 60);
        assert_eq!(config.friction.click_count, 50);
        assert!(config
            .allowed_browser_extensions
            .contains(&"uBlock0@raymondhill.net".to_string()));
        assert_eq!(config.allowed_browser_extensions.len(), 17);
    }

    #[test]
    fn dns_bypass_seal_rule_names_are_the_plaintext_dns_rules() {
        assert_eq!(
            DNS_BYPASS_SEAL_RULE_NAMES,
            [
                "LibreAscent Block Plaintext DNS UDP",
                "LibreAscent Block Plaintext DNS TCP",
            ]
        );
    }

    #[test]
    fn default_config_path_ends_with_libreascent_config_json() {
        let path = default_config_path();
        let text = path.to_string_lossy();

        assert!(text.ends_with("LibreAscent\\config.json") || text.ends_with("LibreAscent/config.json"));
    }

    #[test]
    fn creates_default_config_when_missing() {
        let path = temp_path("missing-config.json");
        let _ = std::fs::remove_file(&path);

        let config = load_or_create(&path).expect("config should be created");

        assert_eq!(config.schema_version, 1);
        assert!(path.exists());
        let _ = std::fs::remove_file(path);
    }

    #[test]
    fn loads_existing_config() {
        let path = temp_path("existing-config.json");
        let mut config = default_config();
        config.included_domains = vec!["example.com".to_string()];
        save(&path, &config).expect("config should save");

        let loaded = load_or_create(&path).expect("config should load");

        assert_eq!(loaded.included_domains, vec!["example.com"]);
        let _ = std::fs::remove_file(path);
    }

    #[test]
    fn clamp_friction_enforces_bounds() {
        let mut config = default_config();

        config.friction = FrictionConfig {
            countdown_seconds: 0,
            click_count: 0,
        };
        config.clamp_friction();
        assert_eq!(config.friction.countdown_seconds, 5);
        assert_eq!(config.friction.click_count, 1);

        config.friction = FrictionConfig {
            countdown_seconds: 99999,
            click_count: 99999,
        };
        config.clamp_friction();
        assert_eq!(config.friction.countdown_seconds, 3600);
        assert_eq!(config.friction.click_count, 999);
    }

    #[test]
    fn window_contains_same_day_range() {
        let mut w = default_friction_window();
        w.enabled = true;
        w.start_hour = 9;
        w.end_hour = 17;
        assert!(!w.contains(8));
        assert!(w.contains(9));
        assert!(w.contains(16));
        assert!(!w.contains(17));
    }

    #[test]
    fn window_contains_wraps_midnight() {
        let mut w = default_friction_window();
        w.enabled = true;
        w.start_hour = 20;
        w.end_hour = 6;
        assert!(w.contains(20));
        assert!(w.contains(23));
        assert!(w.contains(0));
        assert!(w.contains(5));
        assert!(!w.contains(6));
        assert!(!w.contains(12));
    }

    #[test]
    fn window_disabled_or_zero_length_never_matches() {
        let mut w = default_friction_window();
        w.start_hour = 20;
        w.end_hour = 6;
        assert!(!w.contains(23)); // disabled
        w.enabled = true;
        w.start_hour = 8;
        w.end_hour = 8;
        assert!(!w.contains(8)); // zero-length
    }

    #[test]
    fn timebased_locks_inside_window_free_outside() {
        let mut config = default_config();
        config.friction_window = FrictionWindow {
            enabled: true,
            start_hour: 20,
            end_hour: 6,
            countdown_seconds: 300,
            click_count: 200,
        };
        config.friction_mode = FrictionMode::TimeBased;
        assert!(config.active_friction(22).locked);
        assert_eq!(config.active_friction(22).countdown_seconds, 0);
        assert_eq!(config.active_friction(22).click_count, 0);
        assert!(!config.active_friction(12).locked);
    }

    #[test]
    fn timer_mode_uses_countdown_only() {
        let mut config = default_config();
        config.friction_mode = FrictionMode::Timer;
        config.friction = FrictionConfig { countdown_seconds: 60, click_count: 50 };
        let f = config.active_friction(12);
        assert_eq!(f.countdown_seconds, 60);
        assert_eq!(f.click_count, 0);
        assert!(!f.locked);
    }

    #[test]
    fn clicks_mode_uses_clicks_only() {
        let mut config = default_config();
        config.friction_mode = FrictionMode::Clicks;
        config.friction = FrictionConfig { countdown_seconds: 60, click_count: 50 };
        let f = config.active_friction(12);
        assert_eq!(f.countdown_seconds, 0);
        assert_eq!(f.click_count, 50);
        assert!(!f.locked);
    }

    #[test]
    fn timebased_mode_ignores_enabled_flag() {
        let mut config = default_config();
        config.friction_mode = FrictionMode::TimeBased;
        config.friction_window = FrictionWindow {
            enabled: false,
            start_hour: 20,
            end_hour: 6,
            countdown_seconds: 300,
            click_count: 200,
        };
        assert!(config.active_friction(22).locked);
        assert!(!config.active_friction(12).locked);
    }

    #[test]
    fn timebased_full_day_when_start_equals_end() {
        let mut config = default_config();
        config.friction_mode = FrictionMode::TimeBased;
        config.friction_window.start_hour = 0;
        config.friction_window.end_hour = 0;
        assert!(config.active_friction(0).locked);
        assert!(config.active_friction(12).locked);
        assert!(config.active_friction(23).locked);
    }

    #[test]
    fn legacy_config_defaults_to_timer_mode() {
        let path = temp_path("legacy-mode-config.json");
        let json = r#"{
            "schemaVersion": 1,
            "adultBlockingEnabled": true,
            "sources": [],
            "includedDomains": [],
            "excludedDomains": [],
            "keywords": [],
            "blockedApps": [],
            "controlMode": "locked",
            "friction": { "countdownSeconds": 60, "clickCount": 50 }
        }"#;
        std::fs::write(&path, json).expect("write legacy config");
        let loaded = load_or_create(&path).expect("legacy config should load");
        assert_eq!(loaded.friction_mode, FrictionMode::Timer);
        assert_eq!(loaded.allowed_browser_extensions, default_allowed_browser_extensions());
        let _ = std::fs::remove_file(path);
    }

    #[test]
    fn config_without_window_field_loads_with_default() {
        // Old schema-v1 config.json predates friction_window; must still parse.
        let path = temp_path("legacy-config.json");
        let json = r#"{
            "schemaVersion": 1,
            "adultBlockingEnabled": true,
            "sources": [],
            "includedDomains": [],
            "excludedDomains": [],
            "keywords": [],
            "blockedApps": [],
            "controlMode": "locked",
            "friction": { "countdownSeconds": 60, "clickCount": 50 }
        }"#;
        std::fs::write(&path, json).expect("write legacy config");
        let loaded = load_or_create(&path).expect("legacy config should load");
        assert_eq!(loaded.control_mode, ControlMode::Locked);
        assert!(!loaded.friction_window.enabled);
        assert_eq!(loaded.friction_window.start_hour, 20);
        let _ = std::fs::remove_file(path);
    }

    #[test]
    fn clamp_bounds_window_fields() {
        let mut config = default_config();
        config.friction_window = FrictionWindow {
            enabled: true,
            start_hour: 99,
            end_hour: 40,
            countdown_seconds: 0,
            click_count: 0,
        };
        config.clamp_friction();
        assert_eq!(config.friction_window.start_hour, 23);
        assert_eq!(config.friction_window.end_hour, 23);
        assert_eq!(config.friction_window.countdown_seconds, 5);
        assert_eq!(config.friction_window.click_count, 1);
    }

    fn temp_path(name: &str) -> std::path::PathBuf {
        let suffix = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .expect("clock should work")
            .as_nanos();
        std::env::temp_dir().join(format!("libreascent-{suffix}-{name}"))
    }
}

#[cfg(test)]
mod doh_bootstrap_tests {
    use super::*;

    #[test]
    fn doh_bootstrap_hosts_are_blocked_by_a_loaded_blocklist() {
        // The proxy blocks by suffix, so a subdomain of a DoH host is covered too.
        let mut blocklist = crate::blocklist::DomainBlocklist::new(Vec::new(), Vec::new());
        blocklist.extend_blocked(DOH_BOOTSTRAP_HOSTS.iter().map(|h| h.to_string()));

        for host in DOH_BOOTSTRAP_HOSTS {
            assert!(
                blocklist.is_blocked(host),
                "DoH bootstrap host {host} must be blocked"
            );
        }
        // Firefox's default endpoint, the one that made this necessary.
        assert!(blocklist.is_blocked("mozilla.cloudflare-dns.com"));
        // An unrelated domain must still resolve.
        assert!(!blocklist.is_blocked("example.com"));
    }

    #[test]
    fn x_video_host_is_blocked_but_x_itself_is_not() {
        let dir = std::env::temp_dir().join(format!("libreascent-xvideo-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let blocklist = load_blocklist(&dir.join("config.json"));
        let _ = std::fs::remove_dir_all(&dir);

        assert!(blocklist.is_blocked("video.twimg.com"));
        assert!(!blocklist.is_blocked("x.com"));
        assert!(!blocklist.is_blocked("pbs.twimg.com"));
    }

    #[test]
    fn reddit_media_hosts_are_blocked_but_reddit_itself_is_not() {
        let dir = std::env::temp_dir().join(format!("libreascent-redditmedia-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let blocklist = load_blocklist(&dir.join("config.json"));
        let _ = std::fs::remove_dir_all(&dir);

        for host in [
            "v.redd.it",
            "packaged-media.redd.it",
            "i.redd.it",
            "preview.redd.it",
            "external-preview.redd.it",
            "b.thumbs.redditmedia.com",
        ] {
            assert!(blocklist.is_blocked(host), "{host}");
        }
        for host in ["www.reddit.com", "old.reddit.com", "oauth.reddit.com", "redd.it", "www.redditstatic.com", "events.redditmedia.com"] {
            assert!(!blocklist.is_blocked(host), "{host}");
        }
    }

    #[test]
    fn lists_never_block_reddit_except_its_nsfw_host() {
        let dir = std::env::temp_dir().join(format!("libreascent-reddit-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        std::fs::write(
            dir.join("blocklist.txt"),
            "w3-reporting.reddit.com\nevents.redditmedia.com\nnsfw.reddit.com\nbad.example",
        )
        .unwrap();
        let blocklist = load_blocklist(&dir.join("config.json"));
        let _ = std::fs::remove_dir_all(&dir);

        assert!(!blocklist.is_blocked("w3-reporting.reddit.com"));
        assert!(!blocklist.is_blocked("events.redditmedia.com"));
        assert!(blocklist.is_blocked("nsfw.reddit.com"));
        assert!(blocklist.is_blocked("bad.example"));
    }
}
