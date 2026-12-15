import { spawn } from 'node:child_process';
import { ensureManager } from './client.mjs';
const endpoint = await ensureManager(); const url = endpoint.origin + '/#' + endpoint.token;
if (process.argv.includes('--print')) console.log(url);
else { const child = spawn('rundll32.exe', ['url.dll,FileProtocolHandler', url], { stdio: 'ignore' }); child.once('exit', code => { process.exitCode = code ?? 1; }); }
