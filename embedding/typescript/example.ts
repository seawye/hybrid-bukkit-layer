// Example host: loads a plugin library, offers it hybrid.lifecycle with its data folder, runs
// its load, enable and disable hooks and stops. Usage: node example.ts <plugin library>
// SPDX-License-Identifier: Apache-2.0
import * as abi from './generated/hybrid.ts';
import { Host, Plugin, writeText } from './openbukkit-host.ts';

const host = new Host((plugin, level, message) => console.log(`[plugin ${plugin}] ${message}`));
const lifecycle = host.table('HybridLifecycle', {
  major: abi.HYBRID_LIFECYCLE_MAJOR,
  minor: 0,
  data_dir: host.callback('HybridLifecycle_data_dirFn', (plugin: number, out: unknown) => writeText(out, 'plugins/hello/')),
});
host.provide(abi.HYBRID_LIFECYCLE_NAME, abi.HYBRID_LIFECYCLE_MAJOR, 0, lifecycle);
const plugin = Plugin.open(process.argv[2]);
plugin.load(host, 1);
plugin.enable();
plugin.disable();
host.close();
console.log('host stopped');
