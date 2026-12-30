import { execFile } from 'node:child_process';
import { createHmac, randomBytes } from 'node:crypto';
import { lstat, open, readdir, realpath } from 'node:fs/promises';
import { homedir } from 'node:os';
import path from 'node:path';
import { promisify } from 'node:util';
import { allowedChatPath } from './chat-files.mjs';

const fail = (status, message) => Object.assign(Error(message), { status });
const sortNames = new Intl.Collator('zh-CN', { numeric: true });
const pageSize = 100;
const invalidPathChars = /[\x00-\x1f:]/;
const privateNames = /(?:^|[\\/])(?:\.[^\\/]+|AppData|CodexLAN|desktop\.ini|(?:[^\\/]*[._-])?(?:auth|secrets?|credentials?|passwords?|tokens?|private[-_]key)(?:[._-][^\\/]*)?)(?:[\\/]|$)/i;

async function computerRoots() {
  if (process.platform !== 'win32') return [{ name: '主目录', path: homedir() }];
  const command = `
    [Console]::OutputEncoding = [Text.Encoding]::UTF8
    $desktop = [Environment]::GetFolderPath('DesktopDirectory')
    $drives = @([IO.DriveInfo]::GetDrives() | Where-Object { $_.IsReady -and $_.DriveType -in @('Fixed', 'Removable') } | ForEach-Object { @{ name = $_.Name.TrimEnd('\\'); path = $_.RootDirectory.FullName } })
    ConvertTo-Json -Compress -Depth 4 -InputObject @{ desktop = $desktop; drives = $drives }`;
  try {
    const powershell = path.join(process.env.SystemRoot || 'C:\\Windows', 'System32/WindowsPowerShell/v1.0/powershell.exe');
    const { stdout } = await promisify(execFile)(powershell, ['-NoProfile', '-NonInteractive', '-Command', command], { windowsHide: true, timeout: 5000 });
    const result = JSON.parse(stdout);
    const roots = [];
    if (typeof result.desktop === 'string' && result.desktop) roots.push({ name: '桌面', path: result.desktop });
    for (const drive of Array.isArray(result.drives) ? result.drives : [result.drives]) {
      if (drive && typeof drive.name === 'string' && typeof drive.path === 'string') roots.push(drive);
    }
    return roots;
  } catch { return []; }
}

export function allowedComputerName(target, directory) {
  return !privateNames.test(target) && allowedChatPath(target, directory);
}

export function allowedComputerPath(target, directory) {
  return path.isAbsolute(target) && !/^[\\/]{2}/.test(target) && allowedComputerName(target, directory)
    && !invalidPathChars.test(target.slice(path.parse(target).root.length));
}

async function checked(target, directory) {
  if (!allowedComputerPath(target, directory)) throw fail(403, '此位置不可选');
  const stat = await lstat(target, { bigint: directory });
  if ((directory ? !stat.isDirectory() : !stat.isFile() || stat.nlink !== 1)
      || path.relative(target, await realpath(target)) !== '') throw fail(403, '此位置不可选');
  return stat;
}

function selectableFolder(target) {
  return path.parse(target).root !== target;
}

export function folderIdentity(stat) {
  return `${stat.dev}:${stat.ino}:${stat.birthtimeNs}`;
}

export async function verifyComputerFolder(file) {
  const stat = await checked(file.path, true).catch(() => null);
  if (!stat || !selectableFolder(file.path) || folderIdentity(stat) !== file.identity) {
    throw fail(409, `电脑文件夹「${file.name}」已移动、被替换或无法访问，请移除后重新选择`);
  }
}

/** The client can only select entries previously listed for this device and chat. */
export class ComputerFiles {
  #secret = randomBytes(32);
  #entries = new Map();
  #rootProvider;

  constructor({ rootProvider = computerRoots } = {}) {
    this.#rootProvider = rootProvider;
  }

  #entry(scope, target, name, directory) {
    // The desktop shortcut and its location under a drive share one selection.
    const id = createHmac('sha256', this.#secret).update(JSON.stringify([scope, target, directory])).digest('hex');
    this.#entries.delete(id);
    if (this.#entries.size >= 16384) this.#entries.delete(this.#entries.keys().next().value);
    this.#entries.set(id, { scope, target, directory, name });
    return { id, name, directory, selectable: !directory || selectableFolder(target) };
  }

  async #resolve(scope, id, directory) {
    const entry = this.#entries.get(id);
    if (!entry || entry.scope !== scope || (directory !== undefined && entry.directory !== directory)) throw fail(403, '选择已失效，请重新选择电脑文件');
    const stat = await checked(entry.target, entry.directory);
    return { ...entry, stat };
  }

  async list(scope, cwd, id, offset = 0, query = '', descending = false) {
    if (!Number.isSafeInteger(offset) || offset < 0) throw fail(400, '无效的分页位置');
    const search = String(query).trim().toLowerCase();
    const matches = name => !search || name.toLowerCase().includes(search);
    if (!id) {
      const roots = await this.#rootProvider();
      const entries = [];
      const seen = new Set();
      for (const root of roots) {
        if (!root || typeof root.name !== 'string' || !root.name || typeof root.path !== 'string' || !path.isAbsolute(root.path)) continue;
        const target = path.resolve(root.path);
        const key = process.platform === 'win32' ? target.toLowerCase() : target;
        if (seen.has(key) || !await checked(target, true).catch(() => null)) continue;
        seen.add(key);
        entries.push(this.#entry(scope, target, root.name, true));
      }
      return { entries: (descending?entries.reverse():entries).filter(item=>matches(item.name)) };
    }
    const { target } = await this.#resolve(scope, id, true);
    // #resolve checked the parent path. Each Dirent contributes just one new component.
    const children = (await readdir(target, { withFileTypes: true }))
      .filter(item => {
        if (!matches(item.name) || invalidPathChars.test(item.name)) return false;
        const directory = item.isDirectory();
        return (directory || item.isFile()) && allowedComputerName(item.name, directory);
      })
      .sort((a, b) => Number(b.isDirectory()) - Number(a.isDirectory()) || (descending?-1:1)*sortNames.compare(a.name, b.name));
    const entries = children.slice(offset, offset + pageSize).map(item =>
      this.#entry(scope, path.join(target, item.name), item.name, item.isDirectory()));
    const next = offset + entries.length;
    return { entries, ...(next < children.length ? { next } : {}) };
  }

  async download(scope,id){
    const {target,name}=await this.#resolve(scope,id,false);
    return {path:target,name};
  }
  async attach(scope, id, store, options) {
    const { target, stat, directory, name } = await this.#resolve(scope, id);
    if (directory) {
      if (!selectableFolder(target)) throw fail(403, '请打开磁盘后选择文件夹');
      return store.referenceDirectory({ ...options, name, target, identity: folderIdentity(stat) });
    }
    const handle = await open(target, 'r');
    try {
      const opened = await handle.stat();
      if (!opened.isFile() || opened.dev !== stat.dev || opened.ino !== stat.ino || opened.nlink !== 1) throw fail(409, '文件已变化，请重新选择');
      let cancelled = false;
      const cancelStream = () => { cancelled = true; };
      async function* snapshot() {
        const blockSize = 512 * 1024;
        const buffer = Buffer.allocUnsafe(Math.min(opened.size, 2 * blockSize));
        const first = buffer.subarray(0, blockSize);
        const second = buffer.subarray(blockSize);
        let bytes = 0;
        // A read can fail while the consumer is still writing the preceding block.
        const read = block => handle.read(block, 0, Math.min(block.length, opened.size - bytes), bytes)
          .catch(error => ({ error }));
        let pending;
        while (!cancelled && bytes < opened.size) {
          const { bytesRead, buffer: chunk, error } = await (pending ?? read(first));
          if (error) throw error;
          if (cancelled || !bytesRead) break;
          bytes += bytesRead;
          // UploadStore.receive finishes each write before requesting the next block.
          if (bytes < opened.size && second.length) pending = read(chunk === first ? second : first);
          yield bytesRead === chunk.length ? chunk : chunk.subarray(0, bytesRead);
        }
        const after = await handle.stat();
        if (cancelled) throw fail(409, '文件复制已取消');
        if (bytes !== opened.size || after.size !== opened.size || after.mtimeMs !== opened.mtimeMs) throw fail(409, '文件正在修改，请稍后重试');
      }
      const mime = { '.png':'image/png', '.jpeg':'image/jpeg', '.jpg':'image/jpeg', '.gif':'image/gif', '.webp':'image/webp' }[path.extname(target).toLowerCase()];
      return await store.receive(snapshot(), { ...options, local:true, name: path.basename(target), mime, cancelStream });
    } finally { await handle.close(); }
  }
}
