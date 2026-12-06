import test from 'node:test';
import assert from 'node:assert/strict';
import { once } from 'node:events';
import { WebSocket } from 'ws';
import { createRoomServer } from './room-server.mjs';

function client(address) {
  const ws = new WebSocket(address, { handshakeTimeout: 12000 });
  const journal = [];
  ws.on('message', bytes => journal.push(JSON.parse(bytes)));
  return {
    ws,
    open: once(ws, 'open'),
    send: value => ws.send(JSON.stringify(value)),
    async take(type, accept = () => true) {
      const deadline = Date.now() + 4500;
      while (Date.now() < deadline) {
        const index = journal.findIndex(message => message.type === type && accept(message));
        if (index >= 0) return journal.splice(index, 1)[0];
        await new Promise(resolve => setTimeout(resolve, 10));
      }
      assert.fail('No ' + type + ' received: ' + JSON.stringify(journal.map(item => item.type)));
    }
  };
}

const external = process.env.LISTEN_TOGETHER_TEST_URL;

test('a group room enforces permissions and orders commands, snapshots and reconnects', async t => {
  let url = external;
  if (!url) {
    const { server, sockets } = createRoomServer();
    server.listen(0, '127.0.0.1');
    await once(server, 'listening');
    t.after(async () => {
      for (const socket of sockets.clients) socket.terminate();
      const closed = once(server, 'close');
      server.close();
      await closed;
    });
    url = 'ws://127.0.0.1:' + server.address().port + '/group/ws';
  }
  const clients = [];
  async function connect() {
    const connection = client(url);
    clients.push(connection);
    await connection.open;
    return connection;
  }
  t.after(() => {
    for (const item of clients) if (item.ws.readyState === WebSocket.OPEN) item.ws.close();
  });
  const host = await connect();
  host.send({ type: 'create' });
  const invite = await host.take('welcome');
  assert.match(invite.code, /^[0-9]{6}$/);
  assert.equal(invite.role, 'host');
  assert.equal(invite.online, 1);
  assert.equal(invite.shared, false);

  const song = { type: 'state', epoch: 0, song: '455', title: 'Test', position: 3400,
    duration: 123000, playing: true, rate: 1, at: Date.now() };
  host.send(song);
  await host.take('state', m => m.rev === 1);
  host.send({ type: 'ping', t: 12345 });
  assert.equal((await host.take('pong')).t, 12345);

  async function join() {
    const member = await connect();
    member.send({ type: 'join', code: invite.code });
    return [member, await member.take('welcome')];
  }
  const [first, firstWelcome] = await join();
  const [second, secondWelcome] = await join();
  const [third, thirdWelcome] = await join();
  assert.equal(firstWelcome.state.song, '455');
  assert.equal(secondWelcome.role, 'guest');
  assert.equal(thirdWelcome.online, 4);
  assert.notEqual(firstWelcome.token, secondWelcome.token);

  first.send({ type: 'permission', shared: true });
  second.send({ type: 'control', command: 'pause' });
  await second.take('notice');
  host.send({ type: 'permission', shared: true });
  await third.take('room', m => m.shared);
  first.send({ type: 'control', command: 'pause' });
  second.send({ type: 'control', command: 'song', song: '456' });
  const one = await host.take('state', m => m.epoch === 1);
  const two = await host.take('state', m => m.epoch === 2);
  const latest = [one, two].sort((a, b) => b.rev - a.rev)[0];
  assert.equal(latest.origin, 'control');
  assert.equal(latest.song, '456');
  assert.equal((await third.take('state', m => m.epoch === 2)).rev, latest.rev);

  host.send({ ...song, song: '999' });
  first.send({ ...song, epoch: 2, song: '998' });
  host.send({ ...song, epoch: 2, song: '456', playing: false });
  const confirmed = await second.take('state', m => m.origin === 'player' && m.epoch === 2);
  assert.equal(confirmed.song, '456');
  assert.equal(confirmed.rev, latest.rev + 1);

  host.send({ type: 'permission', shared: false });
  await first.take('room', m => !m.shared && m.epoch === 2);
  first.send({ type: 'control', command: 'play' });
  await first.take('notice');
  host.send({ type: 'control', command: 'skip', delta: 15000 });
  assert.equal((await third.take('state', m => m.epoch === 3)).position, 18400);

  first.ws.terminate();
  await host.take('room', m => m.online === 3 && m.epoch === 3);
  const resumed = await connect();
  resumed.send({ type: 'resume', token: firstWelcome.token });
  assert.equal((await resumed.take('welcome')).state.epoch, 3);
  assert.equal((await host.take('room', m => m.online === 4 && m.epoch === 3)).hostOnline, true);
  resumed.send({ type: 'leave' });
  await resumed.take('ended');
  await host.take('room', m => m.online === 3 && m.epoch === 3);

  host.ws.terminate();
  await third.take('room', m => !m.hostOnline);
  const hostAgain = await connect();
  hostAgain.send({ type: 'resume', token: invite.token });
  assert.equal((await hostAgain.take('welcome')).role, 'host');
  await third.take('room', m => m.hostOnline && m.epoch === 3);
  hostAgain.send({ type: 'leave' });
  await third.take('ended');

  const late = await connect();
  late.send({ type: 'resume', token: secondWelcome.token });
  await late.take('error');
});

test('queue messages broadcast to other members and respect permission flag', async t => {
  const { server, sockets } = createRoomServer();
  server.listen(0, '127.0.0.1');
  await once(server, 'listening');
  t.after(async () => {
    for (const socket of sockets.clients) socket.terminate();
    const closed = once(server, 'close');
    server.close();
    await closed;
  });
  const url = 'ws://127.0.0.1:' + server.address().port + '/group/ws';
  const host = client(url);
  await host.open;
  host.send({ type: 'create' });
  const welcome = await host.take('welcome');

  const guest = client(url);
  await guest.open;
  guest.send({ type: 'join', code: welcome.code });
  await guest.take('welcome');

  guest.send({ type: 'queue', kind: 'song', mode: 'tail', title: 'Locked', songs: ['111'] });
  await guest.take('notice');

  host.send({ type: 'queue', kind: 'album', mode: 'next', title: 'Test Album', songs: ['101', '102'] });
  const ack = await host.take('queueAck');
  assert.equal(ack.delivered, 1);
  assert.equal(ack.count, 2);
  const received = await guest.take('queue');
  assert.equal(received.kind, 'album');
  assert.equal(received.mode, 'next');
  assert.deepEqual(received.songs, ['101', '102']);
  host.ws.close();
  guest.ws.close();
});

test('chat broadcasts to all members regardless of permission and keeps history for join/resume', async t => {
  let url = external;
  if (!url) {
    const { server, sockets } = createRoomServer();
    server.listen(0, '127.0.0.1');
    await once(server, 'listening');
    t.after(async () => {
      for (const socket of sockets.clients) socket.terminate();
      const closed = once(server, 'close');
      server.close();
      await closed;
    });
    url = 'ws://127.0.0.1:' + server.address().port + '/group/ws';
  }
  const clients = [];
  async function connect() {
    const connection = client(url);
    clients.push(connection);
    await connection.open;
    return connection;
  }
  t.after(() => {
    for (const item of clients) if (item.ws.readyState === WebSocket.OPEN) item.ws.close();
  });

  const host = await connect();
  host.send({ type: 'create', name: 'Alice' });
  const hostWelcome = await host.take('welcome');
  assert.equal(hostWelcome.selfId, 'm1');
  assert.equal(hostWelcome.name, 'Alice');
  assert.deepEqual(hostWelcome.chatHistory, []);

  const guest1 = await connect();
  guest1.send({ type: 'join', code: hostWelcome.code, name: 'Bob' });
  const g1Welcome = await guest1.take('welcome');
  assert.equal(g1Welcome.selfId, 'm2');
  assert.equal(g1Welcome.name, 'Bob');

  // Even when room.shared is false, guests can chat freely.
  guest1.send({ type: 'chat', text: '   Hello room!   ' });
  const chatFromBobAtHost = await host.take('chat');
  const chatFromBobAtSelf = await guest1.take('chat');
  assert.equal(chatFromBobAtHost.senderId, 'm2');
  assert.equal(chatFromBobAtHost.name, 'Bob');
  assert.equal(chatFromBobAtHost.text, 'Hello room!');
  assert.equal(chatFromBobAtSelf.id, chatFromBobAtHost.id);

  // Empty chat is ignored; profile updates reflect on subsequent messages.
  host.send({ type: 'chat', text: '   ' });
  host.send({ type: 'profile', name: 'DJ Alice' });
  const ack = await host.take('profileAck');
  assert.equal(ack.name, 'DJ Alice');

  host.send({ type: 'chat', text: 'Welcome!' });
  const chatFromAlice = await guest1.take('chat');
  assert.equal(chatFromAlice.senderId, 'm1');
  assert.equal(chatFromAlice.name, 'DJ Alice');
  assert.equal(chatFromAlice.text, 'Welcome!');

  // Late joiner receives chatHistory in welcome.
  const guest2 = await connect();
  guest2.send({ type: 'join', code: hostWelcome.code });
  const g2Welcome = await guest2.take('welcome');
  assert.equal(g2Welcome.chatHistory.length, 2);
  assert.equal(g2Welcome.chatHistory[0].text, 'Hello room!');
  assert.equal(g2Welcome.chatHistory[1].name, 'DJ Alice');

  // Reconnecting member also receives updated chatHistory on resume.
  guest1.ws.terminate();
  await host.take('room', m => m.online === 2);
  const resumed = await connect();
  resumed.send({ type: 'resume', token: g1Welcome.token });
  const resumedWelcome = await resumed.take('welcome');
  assert.equal(resumedWelcome.selfId, 'm2');
  assert.equal(resumedWelcome.chatHistory.length, 2);

  host.send({ type: 'leave' });
});
