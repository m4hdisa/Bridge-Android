// Adds Bridge's relay hook (bridge_upstream.go, next to this file) to a radiance checkout:
// copies the file into its vpn package and adds the three calls to it. Fails loudly when a line it
// adds its call next to is not there exactly once, so a new radiance commit can't silently build
// without the hook. Usage: node apply.mjs <radiance checkout>
import { copyFileSync, readFileSync, writeFileSync } from 'node:fs'
import { dirname, join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'

const here = dirname(fileURLToPath(import.meta.url))

export function applyBridgeUpstream(work) {
  copyFileSync(join(here, 'bridge_upstream.go'), join(work, 'vpn', 'bridge_upstream.go'))
  patch(join(work, 'vpn', 'boxoptions.go'), [
    {
      // At the end of buildOptions, on the fresh options jsonRoundTrip made.
      anchor: '\t\treturn opts, "", fmt.Errorf("validating options: %w", err)\n\t}\n\n\treturn opts, mode, nil\n',
      with: '\t\treturn opts, "", fmt.Errorf("validating options: %w", err)\n\t}\n\tbridgeUpstream(&opts)\n\n\treturn opts, mode, nil\n'
    }
  ])
  patch(join(work, 'vpn', 'tunnel.go'), [
    {
      anchor: 'func (t *tunnel) loadOutboundsLocked(list servers.ServerList, applyOverrides bool) error {\n\tlist = allowedServers(list)\n',
      with: 'func (t *tunnel) loadOutboundsLocked(list servers.ServerList, applyOverrides bool) error {\n\tlist = bridgeUpstreamList(allowedServers(list))\n'
    },
    {
      anchor: 'func (t *tunnel) updateNonSelectableOutboundsLocked(list servers.ServerList) error {\n\tlist = allowedServers(list)\n',
      with: 'func (t *tunnel) updateNonSelectableOutboundsLocked(list servers.ServerList) error {\n\tlist = bridgeUpstreamList(allowedServers(list))\n'
    }
  ])
}

function patch(file, changes) {
  let text = readFileSync(file, 'utf8').replace(/\r\n/g, '\n')
  for (const { anchor, with: next } of changes) {
    if (text.split(anchor).length !== 2) throw new Error(`radiance ${file} changed: the place Bridge adds its relay call is not there once`)
    text = text.replace(anchor, () => next)
  }
  writeFileSync(file, text)
}

if (process.argv[1] && fileURLToPath(import.meta.url) === resolve(process.argv[1])) {
  if (!process.argv[2]) {
    console.error('usage: node apply.mjs <radiance checkout>')
    process.exit(2)
  }
  applyBridgeUpstream(process.argv[2])
  console.log('Bridge relay hook added to radiance')
}
