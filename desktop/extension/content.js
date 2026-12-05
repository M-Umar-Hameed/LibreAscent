let config = null;
let timer = null;
let lastRun = 0;
let blocked = false;

const VIDEO_SITE = /(^|\.)(x|twitter)\.com$/;

// X plays video inline with no reels URL, so its players are hidden and stopped.
function hideVideos() {
  if (!VIDEO_SITE.test(location.hostname)) return;
  if (!document.getElementById("libreascent-no-video")) {
    const style = document.createElement("style");
    style.id = "libreascent-no-video";
    style.textContent = '[data-testid="videoPlayer"],[data-testid="videoComponent"]{display:none!important}';
    document.documentElement.append(style);
  }
  document.querySelectorAll("video").forEach((v) => v.pause());
}

function check() {
  timer = null;
  lastRun = Date.now();
  if (blocked || !config || !document.body) return;
  hideVideos();
  const text = document.title + "\n" + document.body.innerText.slice(-200000);
  const reason = LibreAscentMatcher.blockReason(location.href, text, config);
  if (reason) {
    blocked = true;
    browser.runtime.sendMessage({ type: "block", reason, url: location.href });
  }
}

function schedule() {
  if (!timer) timer = setTimeout(check, Math.max(0, lastRun + 1000 - Date.now()));
}

// Without a policy the background answers inert and nothing is scanned.
function loadConfig() {
  browser.runtime.sendMessage({ type: "config" }).then((c) => {
    if (!c) throw new Error("no config");
    config = c.inert ? null : c;
    check();
  }).catch(() => {
    if (!config) {
      config = { keywords: DEFAULT_ADULT_KEYWORDS, excludedDomains: [] };
      check();
    }
    setTimeout(loadConfig, 500);
  });
}

loadConfig();
new MutationObserver(schedule).observe(document.documentElement, {
  childList: true,
  subtree: true,
  characterData: true,
});
