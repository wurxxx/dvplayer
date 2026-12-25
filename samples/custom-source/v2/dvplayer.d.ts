// DVPlayer custom source schema 2 / revision 1.
// Include with: /// <reference path="./dvplayer.d.ts" />

type DvJson = string | number | boolean | null | DvJson[] | { [key: string]: DvJson };
type DvRef = string | { kind?: string; id: string };
type DvHeaders = { [key: string]: string };

/** 协议上限（仅类型说明，不提供同名运行时对象）。 */
interface DvLimits {
  pageSize: 500;
  sections: 64;
  libraries: 64;
  filters: 64;
  filterOptions: 500;
  sources: 16;
  programmes: 1000;
  cursorBytes: 2048;
  idBytes: 1024;
  urlBytes: 8192;
}

interface DvRequest {
  id?: DvRef;
  itemId?: DvRef;
  parentId?: DvRef;
  channelId?: DvRef;
  ref?: DvRef;
  playItemId?: DvRef;
  libraryId?: string;
  /** image / media.request 等调用的资源地址。 */
  url?: string;
  /** 媒体回调透传的请求头。 */
  headers?: DvHeaders;
  /** 媒体回调的会话上下文。 */
  context?: DvJson;
  /** 筛选范围的原始 ID；列表范围同时保留 libraryId。 */
  scope?: string;
  relation?: string;
  query?: string;
  cursor?: string;
  page?: number;
  pageSize?: number;
  filters?: { [key: string]: DvJson };
  purpose?: string;
  lineId?: string;
  quality?: string;
  refresh?: boolean;
  [key: string]: unknown;
}

interface DvItem {
  id?: DvRef;
  ref?: DvRef;
  title: string;
  kind?: string;
  parentId?: DvRef;
  seriesId?: DvRef;
  playItemId?: DvRef;
  singleChildId?: DvRef;
  posterPath?: string;
  backdropPath?: string;
  logoPath?: string;
  overview?: string;
  year?: number;
  rating?: number;
  episodeNumber?: number;
  seasonNumber?: number;
  groupKey?: string;
  nextItemId?: DvRef;
  episodeCount?: number;
  lines?: { id: string; name?: string }[];
  [key: string]: unknown;
}

interface DvLibrary {
  itemCount?: number;
  id: string;
  title: string;
  [key: string]: unknown;
}

interface DvSearchMeta {
  indexedCount?: number;
  totalCount?: number;
  indexing?: boolean;
  degraded?: boolean;
}

interface DvPage<T> {
  meta?: DvSearchMeta;
  items: T[];
  nextCursor?: string | null;
  total?: number;
  hasMore?: boolean;
}

interface DvHomeSection {
  itemCount?: number;
  id: string;
  title: string;
  kind?: string;
  moreId?: DvRef;
  items?: DvItem[];
}

interface DvHomeFeed {
  sections: DvHomeSection[];
}

interface DvFilterOption {
  value?: string;
  id?: string;
  label?: string;
}

interface DvFilterDefinition {
  key?: string;
  id?: string;
  label?: string;
  title?: string;
  type?: string;
  options?: DvFilterOption[];
  dependsOn?: { key: string };
}

interface DvPlaySource {
  id: string;
  url: string;
  name?: string;
  headers?: DvHeaders;
  [key: string]: unknown;
}

interface DvPlayPlan {
  sources: DvPlaySource[];
  defaultSourceId?: string;
  options?: Array<{ [key: string]: DvJson }>;
  session?: { [key: string]: DvJson };
  [key: string]: unknown;
}

interface DvProgramme {
  id: string;
  title: string;
  startMs: number;
  endMs?: number;
  canCatchup?: boolean;
  current?: boolean;
  playItemId?: DvRef;
  posterPath?: string;
  description?: string;
  [key: string]: unknown;
}

interface DvImageResult {
  url: string;
  headers?: DvHeaders;
  decode?: { algorithm: "aes-cbc"; key: string; iv: string; padding: "none" | "pkcs7" };
}

interface DvMediaPlaylist {
  manifest?: string;
  baseUrl?: string;
  headers?: DvHeaders;
}

interface DvMediaRequest {
  url?: string;
  headers?: DvHeaders;
}

interface DvSettingsOption {
  value: DvJson;
  label?: string;
}

interface DvSettingsField {
  key: string;
  label?: string;
  type?: "url" | "text" | "number" | "select" | "bool";
  required?: boolean;
  default?: DvJson;
  help?: string;
  min?: number;
  max?: number;
  step?: number;
  options?: DvSettingsOption[];
}

interface DvPermissions {
  domains: string[];
  mediaDomains: string[];
  imageDomains: string[];
  capabilities: string[];
  optionalCapabilities?: string[];
  http?: boolean;
}

interface DvSourceDefinition {
  schema: 2;
  revision: 1;
  id: string;
  name: string;
  version: string;
  publisher?: string;
  description?: string;
  features: string[];
  permissions: DvPermissions;
  settings?: { fields?: DvSettingsField[] };
  libraries?: (env: DvEnv, req: DvRequest) => Promise<DvLibrary[]>;
  home?: (env: DvEnv, req: DvRequest) => Promise<DvHomeFeed | DvHomeSection[]>;
  filters?: (env: DvEnv, req: DvRequest) => Promise<DvFilterDefinition[] | { filters: DvFilterDefinition[] }>;
  list?: (env: DvEnv, req: DvRequest) => Promise<DvPage<DvItem>>;
  search?: (env: DvEnv, req: DvRequest) => Promise<DvPage<DvItem>>;
  detail?: (env: DvEnv, req: DvRequest) => Promise<DvItem>;
  children?: (env: DvEnv, req: DvRequest) => Promise<DvPage<DvItem>>;
  play?: (env: DvEnv, req: DvRequest) => Promise<DvPlayPlan>;
  programmes?: (env: DvEnv, req: DvRequest) => Promise<DvProgramme[] | { items: DvProgramme[] }>;
  resolveMeta?: (env: DvEnv, req: DvRequest) => Promise<DvItem | null>;
  image?: (env: DvEnv, req: DvRequest) => Promise<DvImageResult>;
  media?: {
    playlist?: (env: DvEnv, req: DvRequest) => Promise<DvMediaPlaylist>;
    request?: (env: DvEnv, req: DvRequest) => Promise<DvMediaRequest>;
  };
}

interface DvHttpRequest {
  url: string;
  method?: string;
  query?: { [key: string]: DvJson };
  headers?: { [key: string]: string | number | boolean };
  bodyBase64?: string;
  responseType?: "text" | "base64";
  timeoutMs?: number;
  maxResponseBytes?: number;
  maxBytes?: number;
}

interface DvHttpResponse {
  status: number;
  url: string;
  headers: DvHeaders;
  data?: string;
  body?: string;
}

interface DvHtmlSelection {
  [index: number]: unknown;
  length: number;
  find(selector: string): DvHtmlSelection;
  first(): DvHtmlSelection;
  last(): DvHtmlSelection;
  eq(index: number): DvHtmlSelection;
  toArray(): unknown[];
  get(index: number): unknown;
  attr(name: string): string | undefined;
  attr(name: string, value: unknown): DvHtmlSelection;
  removeAttr(name: string): DvHtmlSelection;
  text(): string;
  html(): string | undefined;
  next(): DvHtmlSelection;
  prev(): DvHtmlSelection;
  closest(selector: string): DvHtmlSelection;
  children(selector?: string): DvHtmlSelection;
  parent(): DvHtmlSelection;
  is(selector: string): boolean;
  hasClass(name: string): boolean;
  addClass(name: string): DvHtmlSelection;
  removeClass(name: string): DvHtmlSelection;
  map<T>(fn: (this: unknown, index: number, node: unknown) => T | null | undefined): T[];
}

interface DvHtmlRoot {
  (input?: string | object): DvHtmlSelection;
  root: unknown;
  query(selector: string): DvHtmlSelection;
}

interface DvEnv {
  store: DvHost["store"];
  cache: {
    get(key: string): Promise<string | undefined>;
    set(key: string, value: string, ttlMs?: number): Promise<void>;
    remove(key: string): Promise<void>;
    clear(prefix?: string): Promise<number>;
    stats(prefix?: string): Promise<{ count: number; bytes: number }>;
  };
  settings: { [key: string]: DvJson };
  capabilities: { [key: string]: boolean };
  signal: {
    readonly aborted: boolean;
    throwIfAborted(): void;
  };
  url: {
    resolve(value: string, base?: string | null): string;
    origin(value: string): string;
  };
  http: {
    get(url: string, options?: Omit<DvHttpRequest, "url" | "method">): Promise<DvHttpResponse>;
    batch(requests: DvHttpRequest[], options?: { concurrency?: number }): Promise<Array<
      | { ok: true; value: DvHttpResponse }
      | { ok: false; error: { code: string; message: string; retryable: boolean } }
    >>;
    request(req: DvHttpRequest): Promise<DvHttpResponse>;
  };
  html: {
    load(html: string): DvHtmlRoot;
  };
  browser: {
    run(req: { url: string }): Promise<unknown>;
  };
  fail(code: string, message: string, details?: unknown): never;
}

interface DvHost {
  version: number;
  registerSource(definition: DvSourceDefinition): void;
  log(level: string, message: string): void;
  http: {
    request(req: DvHttpRequest): Promise<DvHttpResponse>;
  };
  crypto: {
    random(n: number): string;
    hash(algo: string, inputBase64: string): string;
    gzip(inputBase64: string): string;
    gunzip(inputBase64: string): string;
    aes(config: {
      decrypt?: boolean;
      cipher: string;
      key: string;
      iv?: string;
      data: string;
      padding?: string;
    }): { data: string };
  };
  store: {
    get(key: string): Promise<string | undefined>;
    set(key: string, value: string): Promise<void>;
    remove(key: string): Promise<void>;
  };
}

declare const dvplayer: DvHost;
declare const host: DvHost;
