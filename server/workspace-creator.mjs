import { randomUUID } from 'node:crypto';
import { fork } from 'node:child_process';
import { lstat, realpath } from 'node:fs/promises';
import path from 'node:path';
import { allowedComputerName, allowedComputerPath, folderIdentity } from './computer-files.mjs';

const fail = (status, message) => Object.assign(Error(message), {status});
const changed = () => fail(409, '工作区父目录不可用或已变化，请在电脑重新授权');
const approved = new WeakSet();

async function directoryIdentity(target) {
  try {
    const stat = await lstat(target, {bigint:true});
    if (!stat.isDirectory() || stat.isSymbolicLink() || !stat.ino ||
        path.relative(target, await realpath(target)) !== '') throw changed();
    return folderIdentity(stat);
  } catch { throw changed(); }
}

// Only the desktop can enroll a directory. A saved grant must not follow a replacement.
export async function approveWorkspaceRoot(target) {
  if (typeof target !== 'string' || !target.isWellFormed() || !allowedComputerPath(target, true) ||
      (process.platform === 'win32' && !/^[a-z]:[\\/]/i.test(target)) ||
      /(?:^|[\\/])\.|[. ](?:[\\/]|$)|[\u202a-\u202e\u2066-\u2069]/.test(target)) throw changed();
  const root = path.resolve(target);
  if (path.dirname(root) === root) throw changed();
  const grant = Object.freeze({id:randomUUID(), path:root, identity:await directoryIdentity(root)});
  approved.add(grant);
  return grant;
}

export function validWorkspaceName(name) {
  return typeof name === 'string' && name.length > 0 && name.length <= 80 && name.isWellFormed() &&
    name === name.trim() && !/^[.]|[.]$|[<>:"/\\|?*\x00-\x1f\x7f\u202a-\u202e\u2066-\u2069]/.test(name) &&
    !/^(?:con|prn|aux|nul|conin\$|conout\$|(?:com|lpt)[0-9\u00b9\u00b2\u00b3]) *(?:\.|$)/i.test(name) &&
    allowedComputerName(name, true);
}

// A private cwd pins the directory without changing the gateway's working directory.
// Do not send the leaf until the helper is ready and the device still has this grant.
function createDirectory(grant, name, check) {
  return new Promise((resolve, reject) => {
    const child = fork(new URL('./workspace-mkdir.mjs', import.meta.url), [], {
      cwd:grant.path, execArgv:[], windowsHide:true, stdio:['ignore','ignore','ignore','ipc'],
      env:process.platform === 'win32' ? {SystemRoot:process.env.SystemRoot} : {},
    });
    let sent = false, failure, outcome;
    const timer = setTimeout(() => child.kill(), 10000);
    child.once('error', () => { child.kill(); });
    child.once('close', () => {
      clearTimeout(timer);
      if (failure) return reject(failure);
      if (outcome?.created && sent) return resolve(outcome.identity);
      if (outcome === 'exists') return reject(fail(409, '同名文件或目录已存在，请先检查电脑'));
      if (outcome === 'changed') return reject(changed());
      reject(sent ? fail(409, '目录创建未确认，请先检查电脑，勿重复创建') : changed());
    });
    child.on('message', message => {
      if (message === 'ready' && !sent) {
        try {
          check();
          sent = true;
          child.send({name, identity:grant.identity});
        } catch (error) { failure = error; child.kill(); }
      } else outcome = message;
    });
  });
}

export class WorkspaceCreator {
  #grant;
  #client;
  #busy = false;

  constructor(client, grant) {
    if (!approved.has(grant) || typeof client?.runSession !== 'function') throw changed();
    this.#client = client;
    this.#grant = grant;
  }

  get root() {
    return {id:this.#grant.id, name:path.basename(this.#grant.path)};
  }

  validate(input) {
    if (!input || input.rootId !== this.#grant.id) throw fail(403, '请选择已授权的工作区父目录');
    if (!validWorkspaceName(input.name) || Object.keys(input).some(key => !['rootId','name'].includes(key)))
      throw fail(400, '请输入 1 到 80 个字符的单级工作区名称');
  }

  async create(input, authorized) {
    const grant = this.#grant;
    const check = () => {
      if (authorized?.() !== true) throw fail(403, '工作区创建授权已撤销');
    };
    check();
    this.validate(input);
    const name = input.name, target = path.join(grant.path, name);
    if (path.dirname(target) !== grant.path) throw changed();
    if (this.#busy) throw fail(429, '正在新建工作区，请稍后再试');
    this.#busy = true;
    let created = false;
    try {
      return await this.#client.runSession('codex_lan_workspace', '新建工作区', async request => {
        if (await directoryIdentity(grant.path) !== grant.identity) throw changed();
        // Never open, reuse or remove a pre-existing directory, even after a lost receipt.
        const identity = await createDirectory(grant, name, check);
        created = true;
        if (!identity || await directoryIdentity(grant.path) !== grant.identity ||
            await directoryIdentity(target) !== identity) throw changed();
        check();
        const {project} = await request('project/create', {idempotencyKey:randomUUID(), name, roots:[{path:target}]});
        if (typeof project?.id !== 'string' || !project.id.trim() || project.name !== name ||
            !Array.isArray(project.roots) || project.roots.length !== 1 ||
            typeof project.roots[0]?.path !== 'string' || !path.isAbsolute(project.roots[0].path) ||
            path.relative(target, project.roots[0].path) !== '' ||
            await directoryIdentity(grant.path) !== grant.identity || await directoryIdentity(target) !== identity)
          throw changed();
        check();
        return {nativeId:project.id};
      });
    } catch (error) {
      if (created) throw Object.assign(fail(409, '已新建项目目录，工作区登记未确认。请先检查电脑，勿重复创建'),
        {directoryCreated:true});
      if (error.status) throw error;
      throw fail(409, '电脑工作区服务不可用');
    } finally { this.#busy = false; }
  }
}
