import { mkdirSync, lstatSync, statSync } from 'node:fs';
import { folderIdentity } from './computer-files.mjs';
import { validWorkspaceName } from './workspace-creator.mjs';

// Resolve only a single relative component in the child process's own cwd.
if (process.send) {
  process.once('message', ({name, identity}) => {
    let result = 'changed';
    try {
      const stat = statSync('.', {bigint:true});
      if (validWorkspaceName(name) && folderIdentity(stat) === identity) {
        mkdirSync(name, {mode:0o700});
        result = {created:true};
        const entry = lstatSync(name, {bigint:true});
        if (entry.isDirectory() && !entry.isSymbolicLink() && entry.ino) result.identity = folderIdentity(entry);
      }
    } catch (error) {
      if (error.code === 'EEXIST') result = 'exists';
    }
    process.send(result);
  });
  process.send('ready');
}
