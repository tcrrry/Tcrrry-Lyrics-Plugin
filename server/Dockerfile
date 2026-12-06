FROM node:22-alpine

WORKDIR /app
COPY package.json ./
RUN npm install --omit=dev
COPY room-server.mjs ./

ENV NODE_ENV=production \
    LISTEN_TOGETHER_HOST=0.0.0.0 \
    LISTEN_TOGETHER_PORT=8768

EXPOSE 8768

HEALTHCHECK --interval=30s --timeout=5s --start-period=5s --retries=3 \
  CMD wget -qO- http://127.0.0.1:${LISTEN_TOGETHER_PORT}/group/healthz >/dev/null || exit 1

CMD ["node", "room-server.mjs"]
