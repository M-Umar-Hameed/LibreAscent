// Build-time guard: fails the build if any explicit/18+/adult or unapproved
// domain is placed in an allowlist or exempt list.
// Run with: node scripts/check-no-explicit-allowlist.js
const fs = require("node:fs");
const path = require("node:path");

const mobileRoot = path.resolve(__dirname, "..");

const EXPLICIT_PATTERNS = [
  /(^|[.\-_])(18|porn|hentai|nsfw|xxx|sex|nhentai|hanime|rule34|erotic|smut|ecchi|adult|onlyfans|xvideos|xnxx|xhamster|pornhub|chaturbate|redtube|youporn|spankbang|mydesi|aagmaal|desihub|desi49|wataa|chudai|mujra|manga18|manhwa18|manhua18|18fx)([.\-_]|$)/i,
  /18\b/i,
];

const APPROVED_EXTENSION_DOMAINS = new Set([
  "mangaread.org",
  "mangakatana.com",
  "mgeko.cc",
  "mangadass.com",
  "claude.ai",
  "claude.com",
  "anthropic.com",
  "google.com",
]);

const APPROVED_LIST_EXEMPT_DOMAINS = new Set([
  "reddit.com",
  "redd.it",
  "redditstatic.com",
  "redditmedia.com",
]);

// Historical migration domains in useBlockingStore.ts; new allowlist entries
// must not be explicit/18+ sites.
const APPROVED_STORE_ALLOW_DOMAINS = new Set([
  "mgeko.cc",
  "tango.me",
  "claude.ai",
  "claude.com",
  "anthropic.com",
  "mangadass.com",
]);

function isExplicitDomain(domain) {
  return EXPLICIT_PATTERNS.some((re) => re.test(domain));
}

function extractStringLiterals(text) {
  const results = [];
  const re = /"([^"]+)"|'([^']+)'/g;
  let m;
  while ((m = re.exec(text)) !== null) {
    results.push(m[1] ?? m[2]);
  }
  return results;
}

function fail(msg) {
  console.error(`check-no-explicit-allowlist FAILED: ${msg}`);
  process.exit(1);
}

// 1. Check mobile/extension/background.js EXCLUDED_DOMAINS
const bgPath = path.join(mobileRoot, "extension", "background.js");
const bgSrc = fs.readFileSync(bgPath, "utf8");
const bgMatch = bgSrc.match(/const\s+EXCLUDED_DOMAINS\s*=\s*\[([\s\S]*?)\]/);
if (!bgMatch) {
  fail("Could not find EXCLUDED_DOMAINS in extension/background.js");
}
for (const domain of extractStringLiterals(bgMatch[1])) {
  if (isExplicitDomain(domain)) {
    fail(`Explicit/18+ domain "${domain}" is forbidden in extension/background.js EXCLUDED_DOMAINS`);
  }
  if (!APPROVED_EXTENSION_DOMAINS.has(domain)) {
    fail(`Unapproved domain "${domain}" in extension/background.js EXCLUDED_DOMAINS`);
  }
}

// 2. Check DomainBlocklist.kt LIST_EXEMPT_DOMAINS
const vpnPath = path.join(
  mobileRoot,
  "modules",
  "freedom-vpn-service",
  "android",
  "src",
  "main",
  "java",
  "expo",
  "modules",
  "freedomvpn",
  "DomainBlocklist.kt",
);
const vpnSrc = fs.readFileSync(vpnPath, "utf8");
const vpnMatch = vpnSrc.match(/LIST_EXEMPT_DOMAINS\s*=\s*setOf\(([\s\S]*?)\)/);
if (!vpnMatch) {
  fail("Could not find LIST_EXEMPT_DOMAINS in DomainBlocklist.kt");
}
for (const domain of extractStringLiterals(vpnMatch[1])) {
  if (isExplicitDomain(domain)) {
    fail(`Explicit/18+ domain "${domain}" is forbidden in DomainBlocklist.kt LIST_EXEMPT_DOMAINS`);
  }
  if (!APPROVED_LIST_EXEMPT_DOMAINS.has(domain)) {
    fail(`Unapproved domain "${domain}" in DomainBlocklist.kt LIST_EXEMPT_DOMAINS`);
  }
}

// 3. Check mobile/stores/useBlockingStore.ts onRehydrateStorage excludedUrls allowlist additions
const storePath = path.join(mobileRoot, "stores", "useBlockingStore.ts");
const storeSrc = fs.readFileSync(storePath, "utf8");
const rehydrateIdx = storeSrc.indexOf("onRehydrateStorage");
if (rehydrateIdx === -1) {
  fail("Could not find onRehydrateStorage in useBlockingStore.ts");
}
const rehydrateSrc = storeSrc.slice(rehydrateIdx);
const excludedBlocks = rehydrateSrc.matchAll(/excludedUrls\s*:\s*([\s\S]*?)(?=includedUrls\s*:|\}\s*\)\s*;)/g);
for (const block of excludedBlocks) {
  const chunk = block[1];
  const enableMatches = chunk.matchAll(/url\s*:\s*["']([^"']+)["'][\s\S]*?enabled\s*:\s*true/g);
  for (const em of enableMatches) {
    const domain = em[1];
    if (isExplicitDomain(domain)) {
      fail(`Explicit/18+ domain "${domain}" is forbidden in useBlockingStore.ts excludedUrls`);
    }
    if (!APPROVED_STORE_ALLOW_DOMAINS.has(domain)) {
      fail(`Unapproved domain "${domain}" enabled in useBlockingStore.ts excludedUrls`);
    }
  }
  const concatMatches = chunk.matchAll(/\.concat\s*\(([\s\S]*?)\)/g);
  for (const cm of concatMatches) {
    for (const lit of extractStringLiterals(cm[1])) {
      if (lit.includes(".") && isExplicitDomain(lit)) {
        fail(`Explicit/18+ domain "${lit}" is forbidden in useBlockingStore.ts excludedUrls.concat`);
      }
      if (lit.includes(".") && !APPROVED_STORE_ALLOW_DOMAINS.has(lit)) {
        fail(`Unapproved domain "${lit}" in useBlockingStore.ts excludedUrls.concat`);
      }
    }
  }
}

console.log("check-no-explicit-allowlist: ok");
