import { createServer } from 'node:http';
import { randomBytes, randomInt } from 'node:crypto';
import { pathToFileURL } from 'node:url';
import { WebSocket, WebSocketServer } from 'ws';

const inviteLifetime = 5 * 60_000;
const roomLifetime = 8 * 60 * 60_000;
const reconnectGrace = 3 * 60_000;
const maxRooms = 200;
const maxMembers = 48;
const maxPosition = 86_400_000;
const maxChatText = 300;
const maxNameLength = 24;
const maxChatHistory = 50;
const token = () => randomBytes(32).toString('base64url');
const songId = value => typeof value === 'string' && /^[0-9]{1,20}$/.test(value);
const validPosition = value => Number.isSafeInteger(value) && value >= 0 && value <= maxPosition;
const sanitizeName = value => typeof value === 'string'
  ? value.replace(/[\u0000-\u001F\u007F]+/g, ' ').trim().slice(0, maxNameLength)
  : '';
const sanitizeChatText = value => typeof value === 'string'
  ? value.replace(/\r\n/g, '\n').replace(/[\u0000-\u0009\u000B-\u001F\u007F]/g, '').trim().slice(0, maxChatText)
  : '';
const memberDisplayName = member => member.name || (member.role === 'host' ? '房主' : '成员 ' + member.id.replace(/^m/, ''));

export function createRoomServer() {
  const rooms = new Map();
  const tokens = new Map();
  const attempts = new Map();
  const server = createServer((req, res) => {
    if (req.method === 'GET' && ['/healthz', '/group/healthz'].includes(req.url)) {
      res.writeHead(200, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' });
      res.end('{"ok":true,"protocol":2}');
    } else {
      res.writeHead(404).end();
    }
  });
  const sockets = new WebSocketServer({ noServer: true, maxPayload: 32768, perMessageDeflate: false });

  function send(socket, data) {
    if (socket?.readyState === WebSocket.OPEN) socket.send(JSON.stringify(data));
  }

  function info(room) {
    return {
      shared: room.shared, online: [...room.members].filter(m => m.socket).length,
      hostOnline: Boolean(room.host.socket), epoch: room.epoch
    };
  }

  function broadcast(room, data) {
    for (const member of room.members) send(member.socket, data);
  }

  function presence(room) {
    broadcast(room, { type: 'room', ...info(room) });
  }

  function remove(member, message) {
    member.room.members.delete(member);
    tokens.delete(member.token);
    send(member.socket, { type: 'ended', message });
    member.socket?.close(1000);
    member.socket = null;
  }

  function end(room, message) {
    rooms.delete(room.code);
    for (const member of room.members) remove(member, message);
  }

  function attach(socket, member) {
    if (member.socket && member.socket !== socket) member.socket.close(4001, 'Replaced');
    socket.member = member;
    member.socket = socket;
    member.offlineAt = 0;
    const { room, role } = member;
    send(socket, {
      type: 'welcome', role, selfId: member.id, name: memberDisplayName(member),
      code: room.code, token: member.token, expires: room.inviteUntil,
      ...info(room), state: room.state, chatHistory: room.chatHistory
    });
    presence(room);
  }

  function makeMember(room, role, rawName) {
    const member = {
      room,
      role,
      id: 'm' + (++room.memberSeq),
      name: sanitizeName(rawName),
      token: token(),
      offlineAt: 0,
      socket: null
    };
    room.members.add(member);
    tokens.set(member.token, member);
    return member;
  }

  function allowAttempt(key, limit) {
    const now = Date.now();
    let window = attempts.get(key);
    if (!window || window.until < now) {
      if (attempts.size >= 5000) return false;
      window = { until: now + 60_000, count: 0 };
      attempts.set(key, window);
    }
    return ++window.count <= limit;
  }

  function reject(socket, message) {
    send(socket, { type: 'error', message });
    socket.close(1008);
  }

  function enter(socket, data, now) {
    if (data.type === 'resume') {
      const member = typeof data.token === 'string' && tokens.get(data.token);
      if (!member || now - member.room.created >= roomLifetime ||
          [member, member.room.host].some(m => m.offlineAt && now - m.offlineAt > reconnectGrace)) {
        return reject(socket, '房间已结束或会话已过期');
      }
      if (typeof data.name === 'string') {
        const nextName = sanitizeName(data.name);
        if (nextName) member.name = nextName;
      }
      return attach(socket, member);
    }
    if (!allowAttempt(socket.address + ':' + data.type, data.type === 'create' ? 6 : 60)) {
      return reject(socket, '操作过于频繁，请稍后再试');
    }
    if (data.type === 'create') {
      if (rooms.size >= maxRooms) return reject(socket, '房间已满，请稍后再试');
      let code;
      do { code = String(randomInt(0, 1_000_000)).padStart(6, '0'); } while (rooms.has(code));
      const room = {
        code, inviteUntil: now + inviteLifetime, created: now, state: null,
        revision: 0, epoch: 0, seekRev: 0, queueSeq: 0, memberSeq: 0, chatSeq: 0,
        shared: false, members: new Set(), chatHistory: []
      };
      room.host = makeMember(room, 'host', data.name);
      rooms.set(code, room);
      return attach(socket, room.host);
    }
    const room = typeof data.code === 'string' && rooms.get(data.code);
    if (data.type !== 'join' || !room || room.inviteUntil < now || !room.host.socket) {
      return reject(socket, '房间码无效、已过期或房主离线');
    }
    if (room.members.size >= maxMembers) return reject(socket, '房间人数已满');
    attach(socket, makeMember(room, 'guest', data.name));
  }

  function emitState(room, state, origin) {
    room.state = { ...state, type: 'state', rev: ++room.revision, epoch: room.epoch, seekRev: room.seekRev, origin };
    broadcast(room, room.state);
  }

  function publish(room, data, now) {
    if (data.epoch !== room.epoch || (data.song !== null && !songId(data.song))) return;
    if (!validPosition(data.position) || !validPosition(data.duration) || typeof data.playing !== 'boolean'
        || !Number.isFinite(data.rate) || data.rate < 0.25 || data.rate > 4 || !Number.isFinite(data.at)) return;
    if (data.seek === true && data.song !== null && data.song === room.state?.song) ++room.seekRev;
    emitState(room, {
      song: data.song, position: data.position, duration: data.duration,
      playing: data.song !== null && data.playing, rate: data.rate,
      at: Math.max(now - 3000, Math.min(now, Math.round(data.at))),
      title: typeof data.title === 'string' ? data.title.slice(0, 120) : ''
    }, 'player');
  }

  function control(member, data, now) {
    const { room, role, socket } = member;
    if (role !== 'host' && (!room.shared || !room.host.socket)) {
      return send(socket, { type: 'notice', message: '房主当前未开放成员控制' });
    }
    const current = room.state;
    const kind = data.command;
    if (kind === 'local' && role === 'host') {
      ++room.epoch;
      if (current) emitState(room, current, 'player');
      else presence(room);
      return;
    }
    let next;
    if (kind === 'song') {
      if (!songId(data.song)) return;
      next = { song: data.song, title: data.song, position: 0, duration: 0, playing: true, rate: 1 };
    } else {
      if (!['play', 'pause', 'seek', 'skip'].includes(kind)) return;
      if (!current?.song) return send(socket, { type: 'notice', message: '请先选一首歌' });
      const elapsed = current.playing ? Math.max(0, now - current.at) * current.rate : 0;
      const limit = current.duration || maxPosition;
      if (kind === 'seek' && !validPosition(data.position)) return;
      if (kind === 'skip' && ![-15000, 15000].includes(data.delta)) return;
      const delta = kind === 'skip' ? data.delta : 0;
      const position = kind === 'seek' ? data.position : Math.max(0, Math.round(current.position + elapsed) + delta);
      next = { ...current, position: Math.min(limit, position),
        playing: kind === 'seek' || kind === 'skip' ? current.playing : kind === 'play' };
    }
    ++room.epoch;
    if (['seek', 'skip', 'song'].includes(kind)) ++room.seekRev;
    delete next.seekRequestId;
    if (kind === 'seek' && typeof data.seekRequestId === 'string' && /^[0-9a-f]{32}$/.test(data.seekRequestId)) {
      next.seekRequestId = data.seekRequestId;
    }
    emitState(room, { ...next, at: now, command: kind }, 'control');
  }

  function relayQueue(member, data, now) {
    const { room, role, socket } = member;
    if (role !== 'host' && (!room.shared || !room.host.socket)) {
      return send(socket, { type: 'notice', message: '房主当前未开放成员控制' });
    }
    if (!Array.isArray(data.songs)) return;
    const songs = data.songs.filter(songId).slice(0, 200);
    if (songs.length === 0) return send(socket, { type: 'notice', message: '未找到可发送的有效曲目 ID' });
    const kind = ['song', 'album', 'playlist'].includes(data.kind) ? data.kind : 'song';
    const mode = data.mode === 'next' ? 'next' : 'tail';
    const title = typeof data.title === 'string' ? data.title.trim().slice(0, 120) : '';
    const id = ++room.queueSeq;
    const payload = { type: 'queue', id, kind, mode, title, songs, fromRole: role, at: now };
    let delivered = 0;
    for (const peer of room.members) {
      if (peer !== member && peer.socket?.readyState === WebSocket.OPEN) {
        send(peer.socket, payload);
        delivered++;
      }
    }
    send(socket, { type: 'queueAck', id, kind, mode, title, count: songs.length, delivered });
  }

  function relayChat(member, data, now) {
    const { room } = member;
    const text = sanitizeChatText(data.text);
    if (!text) return;
    const entry = {
      type: 'chat',
      id: ++room.chatSeq,
      senderId: member.id,
      fromRole: member.role,
      name: memberDisplayName(member),
      text,
      at: now,
    };
    room.chatHistory.push(entry);
    if (room.chatHistory.length > maxChatHistory) room.chatHistory.shift();
    broadcast(room, entry);
  }

  sockets.on('connection', (socket, req) => {
    socket.address = req.headers['cf-connecting-ip'] || req.socket.remoteAddress || 'unknown';
    socket.alive = true;
    socket.opened = Date.now();
    socket.on('error', () => socket.terminate());
    socket.on('pong', () => { socket.alive = true; });
    socket.on('message', (bytes, binary) => {
      let data;
      try { data = JSON.parse(bytes.toString()); } catch { return reject(socket, '消息格式无效'); }
      if (binary || !data || typeof data.type !== 'string') return reject(socket, '消息格式无效');
      const now = Date.now();
      if (!socket.window || now - socket.window.start >= 1000) socket.window = { start: now, count: 0 };
      if (++socket.window.count > 16) return reject(socket, '发送过于频繁');
      const member = socket.member;
      if (!member) return enter(socket, data, now);
      if (member.socket !== socket) return;
      const { room, role } = member;
      switch (data.type) {
        case 'ping':
          if (Number.isSafeInteger(data.t)) send(socket, { type: 'pong', t: data.t, now });
          break;
        case 'leave':
          if (role === 'host') end(room, '房主已结束房间');
          else { remove(member, '已退出房间'); presence(room); }
          break;
        case 'permission':
          if (role === 'host' && typeof data.shared === 'boolean') { room.shared = data.shared; presence(room); }
          break;
        case 'control':
          control(member, data, now);
          break;
        case 'queue':
          relayQueue(member, data, now);
          break;
        case 'profile':
          if (typeof data.name === 'string') {
            member.name = sanitizeName(data.name);
            send(socket, { type: 'profileAck', selfId: member.id, name: memberDisplayName(member) });
          }
          break;
        case 'chat':
          relayChat(member, data, now);
          break;
        case 'state':
          if (role === 'host') publish(room, data, now);
          break;
      }
    });
    socket.on('close', () => {
      const member = socket.member;
      if (!member || member.socket !== socket) return;
      member.socket = null;
      member.offlineAt = Date.now();
      presence(member.room);
    });
  });

  server.on('upgrade', (req, socket, head) => {
    if (!['/ws', '/group/ws'].includes(req.url) || sockets.clients.size >= 500) return socket.destroy();
    sockets.handleUpgrade(req, socket, head, client => sockets.emit('connection', client, req));
  });

  const housekeeping = setInterval(() => {
    const now = Date.now();
    for (const socket of sockets.clients) {
      if (!socket.alive || (!socket.member && now - socket.opened > 10_000)) socket.terminate();
      else { socket.alive = false; socket.ping(); }
    }
    for (const room of rooms.values()) {
      if (now - room.created >= roomLifetime || (room.host.offlineAt && now - room.host.offlineAt >= reconnectGrace)) {
        end(room, '房间已过期');
        continue;
      }
      for (const member of room.members) {
        if (member.role === 'guest' && member.offlineAt && now - member.offlineAt >= reconnectGrace) {
          remove(member, '会话已过期');
        }
      }
    }
    for (const [key, window] of attempts) if (window.until < now) attempts.delete(key);
  }, 15_000).unref();
  server.on('close', () => clearInterval(housekeeping));
  return { server, sockets };
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  const { server } = createRoomServer();
  const port = Number(process.env.LISTEN_TOGETHER_PORT || process.env.PORT || 8768);
  const host = process.env.LISTEN_TOGETHER_HOST || '127.0.0.1';
  server.listen(port, host, () => console.log('一起听房间服务已监听 ' + host + ':' + port));
}
