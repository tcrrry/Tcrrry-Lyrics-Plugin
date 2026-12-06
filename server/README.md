# 一起听开房与部署指南

在 **歌词设置 → 更多工具 → 一起听** 里，发起播放的人创建房间，朋友加入。房主只需要让朋友的设备连到这个房间。

| 两个人的情况 | 房主怎么开房 |
| --- | --- |
| 同一个 Wi-Fi 或手机热点 | 点「局域网建房」，直接发邀请口令 |
| 异地，直接和朋友配对 | 用「免费中继」建房并分享口令 |
| 异地，两端都有公网 IPv6 | 用「IPv6直连」交换邀请和应答口令 |
| 异地，手上有可用的一起听地址 | 「自建服务器」里填地址建房，再发邀请口令 |
| 异地，双方已在用 Tailscale | 可以让房主手机承载房间，但插件仍需适配，见下文 |
| 已有 VPS、软路由或 NAS | 用 Docker Compose 或 Node.js 部署 |

## 免费中继

房主打开「免费中继」创建房间，把邀请口令发给朋友。朋友在同一页输入口令后加入。这个模式使用公共 MQTT 中继，无需部署服务器。连接可用性取决于双方的网络和中继节点。短房间码适合与认识的人配对，请勿公开分享口令或发送敏感信息。

## 双人 IPv6 直连

1. 房主打开 **一起听 → IPv6直连**，点 **发起直连**，复制邀请口令并发给朋友。
2. 朋友在 **IPv6直连** 输入或粘贴邀请口令，点 **提交口令**，再把显示的应答口令发回房主。
3. 房主输入或粘贴应答口令并点 **提交口令**。成功后双方进入同一个房间，可以同步播放、传待播和聊天。使用压缩口令时，双方都升级至 preview.36 或更新版本。

目前直连要求双方具备公网 IPv6。对方可能看到你的公网 IP。连不上时可试用免费中继或自建服务器。直连支持两个人，关闭宿主后需要重新配对。

## 同一个 Wi-Fi 或热点

1. 两台设备接入同一个 Wi-Fi，或者由一人开手机热点、另一人连接。
2. 房主点 **「局域网建房（同 Wi-Fi 免服务器）」**，再点 **「复制邀请口令」** 发给朋友。
3. 朋友在 **一起听** 点 **「粘贴口令直连」**。如果连不上，确认两台设备可以互访，访客 Wi-Fi 可能会隔离设备。

房间运行在房主的手机上。邀请口令里会带上房主手机的地址和房间码。双方分别用自己的 Apple Music 播歌，房间只同步播放状态。

### 异地能用 Tailscale 吗

Tailscale 可以提供两台设备之间的网络连接，房主手机仍可以负责运行房间，因此这个方案无需购买服务器。按这个方案适配后，房主和成员先连到同一个 Tailscale 网络，或由房主通过 Tailscale 把这台设备分享给成员。随后房主在插件里创建房间并发口令，成员粘贴即可加入。连接可能直连，也可能经 Tailscale 中继。[设备共享](https://tailscale.com/docs/features/sharing) · [连接方式](https://tailscale.com/docs/reference/connection-types)

**当前版本的「局域网建房」不能直接这样用。** 房主的建房入口只从本地网络选地址，生成的口令没有 Tailscale 地址。成员端也会拒绝包含 Tailscale 默认 `100.64.0.0/10` 地址的 `ws://` 口令。要支持这个玩法，插件需要提供选用或填写 VPN 地址的入口、生成包含该地址的邀请口令，并让成员连接使用 VPN 路由。[Tailscale 地址说明](https://tailscale.com/docs/concepts/tailscale-ip-addresses)

局域网入口当前接受 `192.168.*`、`10.*` 和 `172.16–31.*` 的 `ws://` 地址。公网中转入口使用 `wss://`。

---

## 异地无现成地址时用 Render

房主可以用一个 GitHub 账户和一个 Render 账户部署。Render 会提供 `onrender.com` 地址。

1. Fork 本仓库到自己的 GitHub。
2. 在 [Render](https://render.com/) 选择 **New → Blueprint**，选中 Fork 的仓库，把 **Blueprint Path** 填成 `server/render.yaml` 并部署。也可以新建 **Web Service**，Root Directory 填 `server`，Build Command 填 `npm install --omit=dev`，Start Command 填 `node room-server.mjs`，实例选 **Free**，并添加环境变量 `LISTEN_TOGETHER_HOST=0.0.0.0`。
3. 部署完成后打开 `https://你的服务名.onrender.com/group/healthz`。显示 `{"ok":true,"protocol":2}` 后，把下面的地址填到插件 **一起听** 的服务器地址，创建房间并复制邀请口令。

   ```text
   wss://你的服务名.onrender.com/group/ws
   ```

[Render 免费实例](https://render.com/docs/free) 约 15 分钟无入站流量会休眠，唤醒约需一分钟。久未使用时，房主先在浏览器打开健康检查地址，等它返回成功后再在插件里建房。免费实例重启后，原来的内存房间需要重新创建。

---

## 有 VPS、软路由或 NAS 时用 Docker Compose

服务端 `room-server.mjs` 在内存中维护房间，单进程最多 200 个房间，每房最多 48 人。

在已安装 Docker 的机器上，进入 `server/` 目录并运行以下命令。

```bash
docker compose up -d
```

服务将监听 `8768` 端口并提供健康检查 `/group/healthz`。随后用 Caddy / Nginx / Cloudflare Tunnel 将 `wss://your-domain.example/group/ws` 反代到本机 `127.0.0.1:8768` 即可。Caddy 极简配置示例：

```caddyfile
your-domain.example {
    reverse_proxy /group/* 127.0.0.1:8768
}
```

---

## 用 Node.js 直接运行

```bash
cd server
npm install --omit=dev
LISTEN_TOGETHER_HOST=127.0.0.1 LISTEN_TOGETHER_PORT=8768 npm start
```

运行内置联调测试：

```bash
npm test
```

---

## 让好友零配置加入（邀请口令）

房主在任意方式建房后点击 **「复制邀请口令」**，会生成一条包含服务地址与 6 位房间码的口令，例如：

```text
tcrrry-listen://wss://your-domain.example/group/ws#123456
```

好友只需整段复制，在插件 **一起听** 弹窗点击 **「粘贴口令直连」**，即可自动填入地址与房间码并加入，无需手动配置服务器。新成员须在建房后的 5 分钟内加入，过期后可重新建房并发新口令。
