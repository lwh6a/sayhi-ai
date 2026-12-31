// 内置模块封装：用动态说明符加载，不依赖 @types/node；只声明本模块实际用到的成员。
export type FsApi = {
  mkdirSync(p: string, o?: { recursive?: boolean; mode?: number }): void;
  readFileSync(p: string | number, enc: 'utf8'): string;
  readFileSync(p: string | number): Uint8Array;
  readdirSync(p: string): string[];
  existsSync(p: string): boolean;
  renameSync(from: string, to: string): void;
  unlinkSync(p: string): void;
  realpathSync(p: string): string;
  readlinkSync(p: string): string;
  lstatSync(p: string): {
    isSymbolicLink(): boolean;
    isDirectory(): boolean;
    isFile(): boolean;
    size: number;
    mode: number;
    uid: number;
  };
  statSync(p: string): { isDirectory(): boolean; isFile(): boolean; size: number };
  chmodSync(p: string, mode: number): void;
  openSync(p: string, flags: string, mode?: number): number;
  writeSync(fd: number, data: string): number;
  fsyncSync(fd: number): void;
  closeSync(fd: number): void;
};

export type PathApi = {
  join(...parts: string[]): string;
  resolve(...parts: string[]): string;
  dirname(p: string): string;
  basename(p: string, ext?: string): string;
  relative(from: string, to: string): string;
  isAbsolute(p: string): boolean;
  sep: string;
};

export type HashApi = { update(data: string | Uint8Array, enc?: 'utf8'): HashApi; digest(enc: 'hex'): string };
export type CryptoApi = { createHash(alg: string): HashApi; randomUUID(): string };
export type OsApi = { homedir(): string };

export type ChildStdin = {
  write(data: string): boolean;
  end(): void;
  on(ev: 'error', cb: (err: Error) => void): void;
};
export type ChildOut = { setEncoding(enc: string): void; on(ev: 'data', cb: (chunk: string) => void): void };
export type Child = {
  stdin: ChildStdin;
  stdout: ChildOut;
  stderr: ChildOut;
  on(ev: 'close', cb: (code: number | null) => void): void;
  on(ev: 'error', cb: (err: Error) => void): void;
  kill(): boolean;
};
export type SpawnApi = {
  spawnSync(
    cmd: string,
    args: string[],
    options: { encoding: 'utf8'; shell: false; timeout: number; maxBuffer: number; env?: Proc['env'] },
  ): { status: number | null; stdout: string | null };
  spawn(
    cmd: string,
    args: string[],
    o: { stdio: ['pipe', 'pipe', 'pipe']; shell: false; cwd?: string; env?: Record<string, string | undefined> },
  ): Child;
};

export type Proc = {
  argv: string[];
  env: Record<string, string | undefined>;
  execPath: string;
  version: string;
  pid: number;
  exitCode: number | undefined;
  stdin: { isTTY?: boolean; setEncoding(enc: 'utf8'): void } & AsyncIterable<string>;
  stdout: { write(data: string): boolean };
  stderr: { write(data: string): boolean };
  cwd(): string;
  getuid?: () => number;
  kill(pid: number, signal?: number | string): boolean;
  exit(code: number): never;
};

export type SqliteStatement = {
  all(...params: unknown[]): Record<string, unknown>[];
};

export type SqliteDatabase = {
  prepare(sql: string): SqliteStatement;
  close(): void;
};

export type SqliteDatabaseCtor = new (
  location: string,
  options?: { readOnly?: boolean; open?: boolean },
) => SqliteDatabase;

export type SqliteApi = {
  DatabaseSync: SqliteDatabaseCtor;
};

const load = async (spec: string): Promise<unknown> => import(spec);

export const fs: FsApi = (await load('node:fs')) as FsApi;
export const path: PathApi = (await load('node:path')) as PathApi;
export const crypto: CryptoApi = (await load('node:crypto')) as CryptoApi;
export const os: OsApi = (await load('node:os')) as OsApi;
const childProcess = (await load('node:child_process')) as SpawnApi;
export const spawn = childProcess.spawn;
export const spawnSync = childProcess.spawnSync;
export const proc: Proc = (globalThis as unknown as { process: Proc }).process;

let sqlitePromise: Promise<SqliteApi | undefined> | undefined;

// 按需惰性加载内置 node:sqlite：不影响 Claude/Opus/Hook 等无关路径。
export async function loadSqlite(): Promise<SqliteApi | undefined> {
  if (!sqlitePromise) {
    sqlitePromise = load('node:sqlite')
      .then((mod) => {
        const api = mod as Partial<SqliteApi> | undefined;
        return api && typeof api.DatabaseSync === 'function' ? (api as SqliteApi) : undefined;
      })
      .catch(() => undefined);
  }
  return sqlitePromise;
}

export function out(text: string): void {
  proc.stdout.write(text + '\n');
}

export function errOut(text: string): void {
  proc.stderr.write(text + '\n');
}

const globals = globalThis as unknown as {
  setTimeout(fn: () => void, ms: number): unknown;
  clearTimeout(handle: unknown): void;
  TextDecoder?: new (label: string, options?: { fatal?: boolean; ignoreBOM?: boolean }) => {
    decode(input: Uint8Array): string;
  };
  Buffer: {
    byteLength(text: string, enc: string): number;
    from(chunk: Uint8Array): { toString(enc: string): string };
  };
};

export function setTimer(fn: () => void, ms: number): unknown {
  return globals.setTimeout(fn, ms);
}

export function clearTimer(handle: unknown): void {
  globals.clearTimeout(handle);
}

// 摘要与限额一律按真实 UTF8 字节数。
export function utf8Bytes(text: string): number {
  return globals.Buffer.byteLength(text, 'utf8');
}

export function decodeChunk(chunk: string | Uint8Array): string {
  return typeof chunk === 'string' ? chunk : globals.Buffer.from(chunk).toString('utf8');
}

// 严格 UTF-8 解码：非法字节序列直接失败，不忽略错误字节，也不静默剥离 BOM。
export function decodeUtf8Strict(bytes: Uint8Array): string | undefined {
  if (typeof globals.TextDecoder !== 'function') return undefined;
  try {
    return new globals.TextDecoder('utf-8', { fatal: true, ignoreBOM: true }).decode(bytes);
  } catch {
    return undefined;
  }
}
