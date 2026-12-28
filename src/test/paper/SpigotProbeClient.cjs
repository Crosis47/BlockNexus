// Loopback client for the disposable Spigot 1.21.11 transfer fixture.
const protocol = require('minecraft-protocol');
const port = Number(process.argv[2]);
if (!Number.isInteger(port) || port < 1 || port > 65535) throw new Error('Invalid fixture port');
const client = protocol.createClient({
  host: '127.0.0.1', port, username: process.argv[3] || 'NexusProbe', auth: 'offline', version: '1.21.11'
});

let loaded = false, sequence = 0, windowId = 0, stateId = 0;
client.on('position', packet => {
  client.write('teleport_confirm', { teleportId: packet.teleportId });
  if (!loaded) {
    loaded = true;
    client.write('player_loaded', {});
  }
});
client.on('open_window', packet => {
  windowId = packet.windowId;
  stateId = 0;
});
for (const event of ['window_items', 'set_slot']) {
  client.on(event, packet => {
    if (packet.windowId === windowId) stateId = packet.stateId;
  });
}
function plainText(component) {
  if (!component) return '';
  const { type, value } = component;
  if (type === 'string') return value;
  if (type === 'list') return value.value.map(child => plainText({ type: value.type, value: child })).join('');
  if (type === 'compound') return plainText(value.text) + plainText(value.extra);
  return '';
}
client.on('system_chat', ({ content }) => {
  const message = plainText(content);
  if (message.startsWith('Nexus ')) console.log(message);
  if (message === 'Nexus placement probe place 7 149 5') {
    client.write('block_place', {
      hand: 0, location: { x: 7, y: 149, z: 5 }, direction: 1,
      cursorX: 0.5, cursorY: 1, cursorZ: 0.5, insideBlock: false, worldBorderHit: false, sequence: ++sequence
    });
  } else if (message === 'Nexus placement probe drop') {
    client.write('block_dig', { status: 4, location: { x: 0, y: 0, z: 0 }, face: 0, sequence: ++sequence });
  } else if (message === 'Nexus craft probe gap drop' || message === 'Nexus craft probe skew shift') {
    client.write('window_click', {
      windowId, stateId, slot: 0, mouseButton: 0, mode: message.endsWith('shift') ? 1 : 4,
      changedSlots: [], cursorItem: null
    });
  }
});
client.on('error', error => { console.error(error); process.exit(2); });
client.on('end', reason => { console.log(reason); process.exit(0); });
setTimeout(() => process.exit(3), 55000);
