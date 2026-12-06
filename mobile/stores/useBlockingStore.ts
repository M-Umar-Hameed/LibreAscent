import AsyncStorage from "@react-native-async-storage/async-storage";
import { DEFAULT_ADULT_KEYWORDS } from "@/data/keywords/defaultAdultKeywords";
import { sqliteStorage } from "@/db/database";
import { mergeDefaultKeywords } from "@/services/blocklistFirstRun";
import type {
  BlockedApp,
  BlockedUrl,
  BlockingCategory,
  BlocklistSource,
  ControlMode,
  SurveillanceConfig,
} from "@/types/blocking";
import { create } from "zustand";
import { createJSONStorage, persist } from "zustand/middleware";

export interface BlockingState {
  // Keywords
  keywords: string[];
  defaultKeywordsApplied: boolean;

  // Websites
  includedUrls: BlockedUrl[];
  excludedUrls: BlockedUrl[];
  siteControlMode: ControlMode;
  siteSurveillance: SurveillanceConfig;

  // Categories
  categories: BlockingCategory[];
  adultBlockingEnabled: boolean;
  adultControlMode: ControlMode;
  adultSurveillance: SurveillanceConfig;
  categoryDomainCounts: Record<string, number>;

  // Custom Sources
  sources: BlocklistSource[];

  // Blocked Apps
  blockedApps: BlockedApp[];

  // Reels blocking (per-app package names that are enabled)
  enabledReelsApps: string[];
  reelsControlMode: ControlMode;
  reelsSurveillance: SurveillanceConfig;

  // Reels actions
  toggleReelsApp: (packageName: string) => void;
  setReelsControlMode: (mode: ControlMode) => void;
  setReelsSurveillance: (config: SurveillanceConfig) => void;

  // NSFW app monitoring (per-app package names scanned for keywords)
  enabledNsfwApps: string[];
  toggleNsfwApp: (packageName: string) => void;

  // Keyword actions
  addKeyword: (keyword: string) => void;
  removeKeyword: (keyword: string) => void;
  removeKeywords: (keywordsToRemove: string[]) => void;
  setKeywords: (keywords: string[]) => void;
  applyDefaultKeywords: () => void;

  // URL actions
  addIncludedUrl: (url: string) => void;
  removeIncludedUrl: (url: string) => void;
  toggleIncludedUrl: (url: string) => void;
  addExcludedUrl: (url: string) => void;
  removeExcludedUrl: (url: string) => void;
  toggleExcludedUrl: (url: string) => void;
  setSiteControlMode: (mode: ControlMode) => void;
  setSiteSurveillance: (config: SurveillanceConfig) => void;

  // Category actions
  toggleCategory: (id: string) => void;
  addCategory: (category: BlockingCategory) => void;
  removeCategory: (id: string) => void;
  updateCategoryDomains: (id: string, domains: string[]) => void;
  setAdultBlockingEnabled: (enabled: boolean) => void;
  setAdultControlMode: (mode: ControlMode) => void;
  setAdultSurveillance: (config: SurveillanceConfig) => void;
  setCategoryDomainCount: (id: string, count: number) => void;

  // Source actions
  addSource: (source: Omit<BlocklistSource, "id">) => void;
  removeSource: (id: string) => void;
  toggleSource: (id: string) => void;
  updateSourceDomains: (id: string, domains: string[]) => void;

  // App actions
  addBlockedApp: (app: BlockedApp) => void;
  removeBlockedApp: (packageName: string) => void;
  toggleBlockedApp: (packageName: string) => void;
  updateAppControl: (packageName: string, config: Partial<BlockedApp>) => void;

  // Mass actions
  importSettings: (data: Partial<BlockingState>) => void;
}

const ALLOW_SWAP_KEY = "allow-swap-2026-10-20b";
const MANGABALL_SWAP_KEY = "allow-swap-2026-10-31c";
const MANGABALL_BLOCK_KEY = "block-mangaball-2026-11-01a";
const CLAUDE_ALLOW_KEY = "allow-claude-2026-11-01a";
const PROXY_KEYWORD_KEY = "drop-proxy-keyword-2026-11-01a";
const TANGO_BLOCK_KEY = "block-tango-2026-11-02a";
const MANGADASS_ALLOW_KEY = "allow-mangadass-2026-11-13a";
const MANGA18FX_BLOCK_KEY = "block-explicit-2026-12-07b";

export const DEFAULT_SOURCES: BlocklistSource[] = [
  {
    id: "steven-black-porn",
    name: "StevenBlack (Porn)",
    url: "https://raw.githubusercontent.com/StevenBlack/hosts/master/alternates/porn-only/hosts",
    format: "hosts",
    enabled: true,
  },
  {
    id: "oisd-nsfw",
    name: "oisd nsfw (Porn)",
    url: "https://nsfw.oisd.nl/domainswild2",
    format: "domains",
    enabled: true,
  },
  {
    id: "hagezi-pro",
    name: "HaGeZi Pro (Ads/Trackers)",
    url: "https://raw.githubusercontent.com/hagezi/dns-blocklists/main/wildcard/pro-onlydomains.txt",
    format: "domains",
    enabled: true,
    category: "ads",
  },
  {
    id: "ut1-redirector",
    name: "UT1 redirector (Web proxies)",
    url: "https://raw.githubusercontent.com/olbat/ut1-blacklists/master/blacklists/redirector/domains",
    format: "domains",
    enabled: true,
    category: "adult",
  },
  {
    id: "ut1-vpn-allow",
    name: "UT1 VPN providers (allowed)",
    url: "https://raw.githubusercontent.com/olbat/ut1-blacklists/master/blacklists/vpn/domains",
    format: "allow",
    enabled: true,
    category: "allow",
  },
];

export const ADS_CATEGORY: BlockingCategory = {
  id: "ads",
  name: "Ads & Trackers",
  description:
    "Blocks ad, tracker, and telemetry domains network-wide via DNS. Aggressive — whitelist sites that break.",
  domains: [],
  enabled: false,
};

export const DEFAULT_CATEGORIES: BlockingCategory[] = [
  {
    id: "adult",
    name: "Adult Content",
    description: "General adult and pornographic websites",
    domains: [],
    enabled: true,
  },
  {
    id: "hentai",
    name: "Hentai",
    description:
      "Animated adult content and manga. (Contains some manga sites; whitelist your fav manga/manhwa/manhua if needed)",
    domains: [],
    enabled: true,
  },
  ADS_CATEGORY,
];

export const useBlockingStore = create<BlockingState>()(
  persist(
    (set, get) => ({
      keywords: [],
      defaultKeywordsApplied: false,
      includedUrls: [],
      excludedUrls: [],
      siteControlMode: "flexible",
      siteSurveillance: { type: "none", value: 0 },
      categories: [...DEFAULT_CATEGORIES],
      adultBlockingEnabled: true,
      adultControlMode: "flexible",
      adultSurveillance: { type: "none", value: 0 },
      categoryDomainCounts: {},
      sources: DEFAULT_SOURCES,
      blockedApps: [],
      enabledReelsApps: [],
      reelsControlMode: "flexible",
      reelsSurveillance: { type: "none", value: 0 },

      toggleReelsApp: (packageName) =>
        set((state) => {
          const exists = state.enabledReelsApps.includes(packageName);
          return {
            enabledReelsApps: exists
              ? state.enabledReelsApps.filter((p) => p !== packageName)
              : [...state.enabledReelsApps, packageName],
          };
        }),
      setReelsControlMode: (mode) => set({ reelsControlMode: mode }),
      setReelsSurveillance: (config) => set({ reelsSurveillance: config }),

      enabledNsfwApps: [],
      toggleNsfwApp: (packageName) =>
        set((state) => {
          const exists = state.enabledNsfwApps.includes(packageName);
          return {
            enabledNsfwApps: exists
              ? state.enabledNsfwApps.filter((p) => p !== packageName)
              : [...state.enabledNsfwApps, packageName],
          };
        }),

      addKeyword: (keyword) =>
        set((state) => {
          const lower = keyword.trim().toLowerCase();
          if (!lower || state.keywords.includes(lower)) return state;
          return { keywords: [...state.keywords, lower] };
        }),

      removeKeyword: (keyword) =>
        set((state) => ({
          keywords: state.keywords.filter((k) => k !== keyword),
        })),

      removeKeywords: (keywordsToRemove) =>
        set((state) => ({
          keywords: state.keywords.filter((k) => !keywordsToRemove.includes(k)),
        })),

      setKeywords: (keywords) => set({ keywords }),

      applyDefaultKeywords: () => {
        // A set that changes nothing still writes the whole store to SQLite.
        if (get().defaultKeywordsApplied) return;
        set((state) => {
          const merged = mergeDefaultKeywords(
            state.keywords,
            false,
            DEFAULT_ADULT_KEYWORDS,
          );
          return {
            keywords: merged.keywords,
            defaultKeywordsApplied: merged.applied,
          };
        });
      },

      addIncludedUrl: (url) =>
        set((state) => {
          const lower = url.trim().toLowerCase();
          if (!lower || state.includedUrls.some((u) => u.url === lower))
            return state;
          return {
            includedUrls: [
              ...state.includedUrls,
              { url: lower, enabled: true },
            ],
          };
        }),

      removeIncludedUrl: (url) =>
        set((state) => ({
          includedUrls: state.includedUrls.filter((u) => u.url !== url),
        })),

      toggleIncludedUrl: (url) =>
        set((state) => ({
          includedUrls: state.includedUrls.map((u) =>
            u.url === url ? { ...u, enabled: !u.enabled } : u,
          ),
        })),

      addExcludedUrl: (url) =>
        set((state) => {
          const lower = url.trim().toLowerCase();
          if (!lower || state.excludedUrls.some((u) => u.url === lower))
            return state;
          return {
            excludedUrls: [
              ...state.excludedUrls,
              { url: lower, enabled: true },
            ],
          };
        }),

      removeExcludedUrl: (url) =>
        set((state) => ({
          excludedUrls: state.excludedUrls.filter((u) => u.url !== url),
        })),

      toggleExcludedUrl: (url) =>
        set((state) => ({
          excludedUrls: state.excludedUrls.map((u) =>
            u.url === url ? { ...u, enabled: !u.enabled } : u,
          ),
        })),

      setSiteControlMode: (mode) => set({ siteControlMode: mode }),
      setSiteSurveillance: (config) => set({ siteSurveillance: config }),

      toggleCategory: (id) =>
        set((state) => ({
          categories: state.categories.map((cat) =>
            cat.id === id ? { ...cat, enabled: !cat.enabled } : cat,
          ),
        })),

      addCategory: (category) =>
        set((state) => ({
          categories: [...state.categories, category],
        })),

      removeCategory: (id) =>
        set((state) => ({
          categories: state.categories.filter((cat) => cat.id !== id),
        })),

      updateCategoryDomains: (id, domains) =>
        set((state) => {
          const uniqueDomains = Array.from(new Set(domains));
          return {
            categories: state.categories.map((cat) =>
              cat.id === id ? { ...cat, domains: uniqueDomains } : cat,
            ),
          };
        }),

      setAdultBlockingEnabled: (enabled) =>
        set({ adultBlockingEnabled: enabled }),

      setAdultControlMode: (mode) => set({ adultControlMode: mode }),
      setAdultSurveillance: (config) => set({ adultSurveillance: config }),

      setCategoryDomainCount: (id, count) =>
        set((state) => ({
          categoryDomainCounts: { ...state.categoryDomainCounts, [id]: count },
        })),

      addSource: (source) =>
        set((state) => ({
          sources: [
            ...state.sources,
            { ...source, id: Math.random().toString(36).substring(7) },
          ],
        })),

      removeSource: (id) =>
        set((state) => ({
          sources: state.sources.filter((s) => s.id !== id),
        })),

      toggleSource: (id) =>
        set((state) => ({
          sources: state.sources.map((s) =>
            s.id === id ? { ...s, enabled: !s.enabled } : s,
          ),
        })),

      updateSourceDomains: (id, domains) =>
        set((state) => ({
          categories: state.categories.map((cat) =>
            cat.id === id ? { ...cat, domains } : cat,
          ),
        })),

      addBlockedApp: (app) =>
        set((state) => {
          if (state.blockedApps.some((a) => a.packageName === app.packageName))
            return state;
          return { blockedApps: [...state.blockedApps, app] };
        }),

      removeBlockedApp: (packageName) =>
        set((state) => ({
          blockedApps: state.blockedApps.filter(
            (a) => a.packageName !== packageName,
          ),
        })),

      toggleBlockedApp: (packageName) =>
        set((state) => ({
          blockedApps: state.blockedApps.map((a) =>
            a.packageName === packageName ? { ...a, enabled: !a.enabled } : a,
          ),
        })),

      updateAppControl: (packageName, config) =>
        set((state) => ({
          blockedApps: state.blockedApps.map((a) =>
            a.packageName === packageName ? { ...a, ...config } : a,
          ),
        })),

      importSettings: (data) =>
        set((state) => ({
          keywords: data.keywords || state.keywords,
          includedUrls: data.includedUrls || state.includedUrls,
          excludedUrls: data.excludedUrls || state.excludedUrls,
          categories: data.categories || state.categories,
          adultBlockingEnabled:
            data.adultBlockingEnabled ?? state.adultBlockingEnabled,
          sources: data.sources || state.sources,
          blockedApps: data.blockedApps || state.blockedApps,
        })),
    }),
    {
      name: "freedom-blocking-store",
      storage: createJSONStorage(() => sqliteStorage),
      // sources is always DEFAULT_SOURCES on launch: never persisted, and
      // merge drops it from blobs written before partialize existed.
      partialize: (state) => {
        const { sources: _sources, ...persisted } = state;
        return persisted;
      },
      merge: (persisted, current) => ({
        ...current,
        ...(persisted as Partial<BlockingState>),
        sources: current.sources,
      }),
      // Every set here writes the whole store back, so each one runs only when
      // its migration changes something.
      onRehydrateStorage: () => (state) => {
        if (state) {
          state.applyDefaultKeywords();

          // Restore default categories if persisted state has none
          if (state.categories.length === 0) {
            state.importSettings({ categories: [...DEFAULT_CATEGORIES] });
          } else if (!state.categories.some((c) => c.id === "ads")) {
            // Existing user predating the ads category — inject it (disabled)
            state.importSettings({
              categories: [...state.categories, ADS_CATEGORY],
            });
          }

          void AsyncStorage.getItem(ALLOW_SWAP_KEY).then((done) => {
            if (done) return;
            const banned = ["manhwaus.net", "nelomanga.net", "mangapill.com"];
            const next = state.excludedUrls.map((u) =>
              u.url === "topmanhua.fan" ||
              u.url === "manhwato.com" ||
              banned.includes(u.url)
                ? { ...u, enabled: false }
                : u,
            );
            if (!next.some((u) => u.url === "mgeko.cc")) {
              next.push({ url: "mgeko.cc", enabled: true });
            }
            const blocked = state.includedUrls.filter(
              (u) => !banned.includes(u.url),
            );
            for (const url of banned) blocked.push({ url, enabled: true });
            state.importSettings({ excludedUrls: next, includedUrls: blocked });
            state.setKeywords(state.keywords.filter((k) => k !== "manganelo"));
            void AsyncStorage.setItem(ALLOW_SWAP_KEY, "1");
          });

          void AsyncStorage.getItem(MANGABALL_SWAP_KEY).then((done) => {
            if (done) return;
            const current = useBlockingStore.getState();
            const site = ["tango.me"];
            const allowed = current.excludedUrls
              .filter((u) => !site.includes(u.url))
              .map((u) =>
                u.url === "manhwato.com" ? { ...u, enabled: false } : u,
              );
            for (const url of site) allowed.push({ url, enabled: true });
            current.importSettings({
              excludedUrls: allowed,
              includedUrls: current.includedUrls.filter(
                (u) => !site.includes(u.url),
              ),
            });
            void AsyncStorage.setItem(MANGABALL_SWAP_KEY, "1");
          });

          void AsyncStorage.getItem(MANGABALL_BLOCK_KEY).then((done) => {
            if (done) return;
            const current = useBlockingStore.getState();
            const blocked = ["mangaball.net", "mangaball.com"];
            current.importSettings({
              excludedUrls: current.excludedUrls
                .filter((u) => u.url !== "tango.me")
                .map((u) =>
                  blocked.includes(u.url) ? { ...u, enabled: false } : u,
                )
                .concat({ url: "tango.me", enabled: true }),
              includedUrls: current.includedUrls
                .filter((u) => !blocked.includes(u.url))
                .concat(blocked.map((url) => ({ url, enabled: true }))),
            });
            void AsyncStorage.setItem(MANGABALL_BLOCK_KEY, "1");
          });

          void AsyncStorage.getItem(CLAUDE_ALLOW_KEY).then((done) => {
            if (done) return;
            const current = useBlockingStore.getState();
            const claude = ["claude.ai", "claude.com", "anthropic.com"];
            current.importSettings({
              excludedUrls: current.excludedUrls
                .filter((u) => !claude.includes(u.url))
                .concat(claude.map((url) => ({ url, enabled: true }))),
            });
            void AsyncStorage.setItem(CLAUDE_ALLOW_KEY, "1");
          });

          void AsyncStorage.getItem(PROXY_KEYWORD_KEY).then((done) => {
            if (done) return;
            const current = useBlockingStore.getState();
            current.setKeywords(current.keywords.filter((k) => k !== "proxy"));
            void AsyncStorage.setItem(PROXY_KEYWORD_KEY, "1");
          });

          void AsyncStorage.getItem(TANGO_BLOCK_KEY).then((done) => {
            if (done) return;
            const current = useBlockingStore.getState();
            current.importSettings({
              excludedUrls: current.excludedUrls.map((u) =>
                u.url === "tango.me" ? { ...u, enabled: false } : u,
              ),
              includedUrls: current.includedUrls
                .filter((u) => u.url !== "tango.me")
                .concat({ url: "tango.me", enabled: true }),
            });
            void AsyncStorage.setItem(TANGO_BLOCK_KEY, "1");
          });

          void AsyncStorage.getItem(MANGADASS_ALLOW_KEY).then((done) => {
            if (done) return;
            const current = useBlockingStore.getState();
            current.importSettings({
              excludedUrls: current.excludedUrls
                .filter((u) => u.url !== "mangadass.com")
                .concat({ url: "mangadass.com", enabled: true }),
              includedUrls: current.includedUrls.filter(
                (u) => u.url !== "mangadass.com",
              ),
            });
            void AsyncStorage.setItem(MANGADASS_ALLOW_KEY, "1");
          });

          void AsyncStorage.getItem(MANGA18FX_BLOCK_KEY).then((done) => {
            if (done) return;
            const current = useBlockingStore.getState();
            const reblocked = ["manga18fx.com", "nhentai.net"];
            current.importSettings({
              excludedUrls: current.excludedUrls.filter(
                (u) => !reblocked.includes(u.url),
              ),
              includedUrls: current.includedUrls
                .filter((u) => !reblocked.includes(u.url))
                .concat(reblocked.map((url) => ({ url, enabled: true }))),
            });
            void AsyncStorage.setItem(MANGA18FX_BLOCK_KEY, "1");
          });

          // Migrate old string[] URLs to BlockedUrl[] objects
          if (
            state.includedUrls.length > 0 &&
            typeof state.includedUrls[0] === "string"
          ) {
            state.importSettings({
              includedUrls: (state.includedUrls as unknown as string[]).map(
                (url) => ({ url, enabled: true }),
              ),
            });
          }
          if (
            state.excludedUrls.length > 0 &&
            typeof state.excludedUrls[0] === "string"
          ) {
            state.importSettings({
              excludedUrls: (state.excludedUrls as unknown as string[]).map(
                (url) => ({ url, enabled: true }),
              ),
            });
          }
        }
      },
    },
  ),
);

/** Helper: get only enabled included URLs as string[] for native sync */
export function getActiveIncludedUrls(): string[] {
  return useBlockingStore
    .getState()
    .includedUrls.filter((u) => u.enabled)
    .map((u) => u.url);
}

/** Helper: get only enabled excluded URLs as string[] for native sync */
export function getActiveExcludedUrls(): string[] {
  return useBlockingStore
    .getState()
    .excludedUrls.filter((u) => u.enabled)
    .map((u) => u.url);
}
