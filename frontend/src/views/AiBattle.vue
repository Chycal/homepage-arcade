<template>
  <div class="ab-page">
    <header class="ab-header">
      <div>
        <h1>⚔️ AI 对战</h1>
        <p class="ab-sub">上传你写的 Lua 五子棋 AI，两人都准备好就开打</p>
      </div>
      <div class="ab-header-right">
        <span class="ab-conn" :class="connClass">{{ connText }}</span>
        <router-link to="/" class="ab-back">返回首页</router-link>
      </div>
    </header>

    <div v-if="!loggedIn" class="ab-card ab-empty">
      <p>AI 对战需要登录后才能上传脚本。</p>
      <router-link to="/login" class="ab-btn ab-btn-primary">去登录</router-link>
    </div>

    <template v-else>
      <div v-if="errorText" class="ab-alert" @click="errorText = ''">
        {{ errorText }}
      </div>

      <!-- 双方信息 -->
      <section class="ab-card">
        <h2 class="ab-title">对局双方</h2>
        <div class="ab-seats">
          <div
            v-for="i in 2"
            :key="i"
            class="ab-seat"
            :class="{ empty: !state.members[i - 1] }"
          >
            <template v-if="state.members[i - 1]">
              <div class="ab-seat-name">
                <span
                  v-if="state.members[i - 1].color"
                  class="ab-stone"
                  :class="state.members[i - 1].color === 1 ? 'black' : 'white'"
                ></span>
                {{ state.members[i - 1].username }}
                <span v-if="state.members[i - 1].userId === myUserId" class="ab-me">我</span>
              </div>
              <div class="ab-seat-script">
                {{ state.members[i - 1].scriptName || '未上传脚本' }}
              </div>
              <div class="ab-seat-state" :class="{ on: state.members[i - 1].ready }">
                {{ state.members[i - 1].ready ? '已准备' : '未准备' }}
              </div>
            </template>
            <template v-else>
              <div class="ab-seat-name ab-waiting">等待玩家加入…</div>
            </template>
          </div>
        </div>
      </section>

      <!-- 上传与准备 -->
      <section v-if="canOperate" class="ab-card">
        <h2 class="ab-title">我的脚本</h2>
        <div class="ab-upload">
          <input
            ref="fileInput"
            type="file"
            accept=".lua,text/plain"
            class="ab-file"
            @change="onFileChange"
          />
          <button class="ab-btn" :disabled="uploading" @click="pickFile">
            {{ uploading ? '上传中…' : '选择 .lua 文件' }}
          </button>
          <span class="ab-hint">
            {{ myScriptName ? '当前：' + myScriptName : '尚未上传' }}
          </span>
        </div>
        <p class="ab-tip">
          脚本必须定义 <code>function move(state)</code>，返回
          <code>{ row = r, col = c }</code>。坐标 1–15，棋盘
          <code>state.board[1..15][1..15]</code>，0 空 / 1 黑 / 2 白。
        </p>
        <div class="ab-actions">
          <button
            class="ab-btn ab-btn-primary"
            :disabled="!myScriptName"
            @click="toggleReady"
          >
            {{ myReady ? '取消准备' : '准备' }}
          </button>
        </div>
      </section>

      <!-- 棋盘 -->
      <section v-if="showBoard" class="ab-card">
        <h2 class="ab-title">
          {{ state.phase === 'PLAYING' ? '对局进行中' : '对局结果' }}
          <span v-if="state.moveNo" class="ab-moveno">第 {{ state.moveNo }} 手</span>
        </h2>
        <div class="ab-board-wrap">
          <div class="ab-board">
            <div
              v-for="(cell, idx) in flatBoard"
              :key="idx"
              class="ab-cell"
              :class="{ last: isLast(idx) }"
            >
              <span v-if="cell === 1" class="ab-piece black"></span>
              <span v-else-if="cell === 2" class="ab-piece white"></span>
            </div>
          </div>
        </div>

        <div v-if="state.result" class="ab-result">
          <strong>{{ resultText }}</strong>
          <p v-if="state.result.reason" class="ab-reason">{{ state.result.reason }}</p>
          <p class="ab-reason">
            共 {{ state.result.moves }} 手，平均每步 {{ state.result.avgReplyMs }}ms
          </p>
        </div>

        <div v-if="state.phase === 'FINISHED'" class="ab-actions">
          <button class="ab-btn ab-btn-primary" @click="restart">再来一局</button>
        </div>
      </section>

      <p v-if="state.phase === 'PLAYING'" class="ab-live">● 正在实时直播双方落子…</p>
    </template>
  </div>
</template>

<script>
import { isLoggedIn, getAccessToken, authFetch } from '@/utils/auth'

const SIZE = 15

export default {
  name: 'AiBattle',
  data() {
    return {
      loggedIn: isLoggedIn(),
      connState: 'idle', // idle | connecting | open | closed
      state: { phase: 'LOBBY', members: [] },
      myUserId: null,
      errorText: '',
      uploading: false,
      uploadedScriptId: null,
      uploadedScriptName: null,
      ws: null,
      reconnectTimer: null,
      closed: false
    }
  },
  computed: {
    connText() {
      return {
        idle: '未连接',
        connecting: '连接中…',
        open: '已连接',
        closed: '已断开'
      }[this.connState]
    },
    connClass() {
      return this.connState
    },
    myMember() {
      return (this.state.members || []).find((m) => m.userId === this.myUserId) || null
    },
    myScriptName() {
      return this.myMember ? this.myMember.scriptName : null
    },
    myReady() {
      return this.myMember ? this.myMember.ready : false
    },
    canOperate() {
      return this.state.phase === 'LOBBY' || this.state.phase === 'READY'
    },
    showBoard() {
      return this.state.phase === 'PLAYING' || this.state.phase === 'FINISHED'
    },
    flatBoard() {
      const b = this.state.board
      if (!b || !b.length) return []
      const out = []
      for (let r = 0; r < SIZE; r++) {
        for (let c = 0; c < SIZE; c++) out.push(b[r] ? b[r][c] : 0)
      }
      return out
    },
    resultText() {
      const r = this.state.result
      if (!r) return ''
      if (r.winner === 0) return '平局'
      const name = (this.state.members || []).find((m) => m.color === r.winner)
      return name ? `${name.username} 获胜` : (r.winner === 1 ? '黑棋获胜' : '白棋获胜')
    }
  },
  mounted() {
    if (this.loggedIn) this.connect()
  },
  beforeUnmount() {
    this.closed = true
    if (this.reconnectTimer) clearTimeout(this.reconnectTimer)
    if (this.ws) {
      try {
        this.ws.close()
      } catch (e) {
        /* ignore */
      }
    }
  },
  methods: {
    connect() {
      if (this.closed) return
      this.connState = 'connecting'
      const proto = location.protocol === 'https:' ? 'wss' : 'ws'
      const ws = new WebSocket(`${proto}://${location.host}/ws/aibattle`)
      this.ws = ws

      ws.onopen = () => {
        this.connState = 'open'
        this.send({ type: 'join', token: getAccessToken() })
      }
      ws.onmessage = (ev) => this.onMessage(ev)
      ws.onclose = () => {
        this.connState = 'closed'
        if (!this.closed) {
          // 断线后 2 秒重连；对局中断线服务端会判负，重连只用于回看状态
          this.reconnectTimer = setTimeout(() => this.connect(), 2000)
        }
      }
      ws.onerror = () => {
        this.connState = 'closed'
      }
    },
    onMessage(ev) {
      let msg
      try {
        msg = JSON.parse(ev.data)
      } catch (e) {
        return
      }
      if (msg.type === 'joined') {
        this.myUserId = msg.userId
      } else if (msg.type === 'state') {
        this.state = msg
      } else if (msg.type === 'step') {
        this.state.board = msg.board
        this.state.moveNo = msg.moveNo
        this.state.lastMove = { row: msg.row, col: msg.col }
        this.state.phase = 'PLAYING'
      } else if (msg.type === 'error') {
        this.errorText = msg.message
      }
    },
    syncMyId() {
      // 仅作为兜底：正常路径由服务端的 joined 消息直接告知 userId
      if (this.myUserId) return
      const name = localStorage.getItem('username')
      if (!name) return
      const mine = (this.state.members || []).filter((m) => m.username === name)
      if (mine.length === 1) this.myUserId = mine[0].userId
    },
    send(obj) {
      if (this.ws && this.ws.readyState === WebSocket.OPEN) {
        this.ws.send(JSON.stringify(obj))
      }
    },
    pickFile() {
      if (this.$refs.fileInput) this.$refs.fileInput.click()
    },
    async onFileChange(e) {
      const file = e.target.files && e.target.files[0]
      if (!file) return
      this.uploading = true
      this.errorText = ''
      try {
        const form = new FormData()
        form.append('file', file)
        const res = await authFetch('/api/aibattle/scripts', { method: 'POST', body: form })
        const data = await res.json().catch(() => ({}))
        if (!res.ok || !data.success) {
          this.errorText = data.message || '上传失败'
          return
        }
        this.uploadedScriptId = data.scriptId
        this.uploadedScriptName = data.filename
        this.send({ type: 'select_script', scriptId: data.scriptId })
      } catch (err) {
        this.errorText = '上传失败：' + err.message
      } finally {
        this.uploading = false
        if (this.$refs.fileInput) this.$refs.fileInput.value = ''
      }
    },
    toggleReady() {
      this.send({ type: 'ready' })
    },
    restart() {
      this.send({ type: 'restart' })
    },
    isLast(idx) {
      const lm = this.state.lastMove
      if (!lm) return false
      // 服务端坐标是 1-based
      return (lm.row - 1) * SIZE + (lm.col - 1) === idx
    }
  }
}
</script>

<style scoped>
.ab-page {
  max-width: 900px;
  margin: 0 auto;
  padding: 24px 16px 60px;
}

.ab-header {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
  margin-bottom: 18px;
}

.ab-header h1 {
  font-size: 26px;
  margin: 0 0 6px;
  color: #2c3e50;
}

.ab-sub {
  margin: 0;
  font-size: 14px;
  color: #777;
}

.ab-header-right {
  display: flex;
  flex-direction: column;
  align-items: flex-end;
  gap: 8px;
  font-size: 13px;
}

.ab-conn {
  color: #888;
}
.ab-conn.open {
  color: #2e7d32;
}
.ab-conn.connecting {
  color: #ef6c00;
}
.ab-conn.closed {
  color: #c62828;
}

.ab-back {
  color: #4a6cf7;
  text-decoration: none;
}
.ab-back:hover {
  text-decoration: underline;
}

.ab-card {
  background: #fff;
  border: 1px solid #eee;
  border-radius: 12px;
  padding: 18px 20px;
  margin-bottom: 16px;
  box-shadow: 0 1px 3px rgba(0, 0, 0, 0.04);
}

.ab-title {
  font-size: 16px;
  margin: 0 0 14px;
  color: #2c3e50;
  display: flex;
  align-items: center;
  gap: 10px;
}

.ab-moveno {
  font-size: 12px;
  font-weight: 400;
  color: #888;
}

.ab-seats {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 12px;
}

.ab-seat {
  border: 1px solid #eee;
  border-radius: 10px;
  padding: 12px 14px;
  background: #fafafa;
}
.ab-seat.empty {
  border-style: dashed;
  background: #fcfcfc;
}

.ab-seat-name {
  font-weight: 600;
  color: #333;
  display: flex;
  align-items: center;
  gap: 6px;
}
.ab-waiting {
  font-weight: 400;
  color: #aaa;
}

.ab-me {
  font-size: 11px;
  background: #e8f0fe;
  color: #1a56db;
  border-radius: 4px;
  padding: 1px 5px;
}

.ab-seat-script {
  font-size: 12px;
  color: #777;
  margin-top: 6px;
  word-break: break-all;
}

.ab-seat-state {
  font-size: 12px;
  color: #999;
  margin-top: 6px;
}
.ab-seat-state.on {
  color: #2e7d32;
  font-weight: 600;
}

.ab-stone {
  width: 10px;
  height: 10px;
  border-radius: 50%;
  display: inline-block;
}
.ab-stone.black {
  background: #333;
}
.ab-stone.white {
  background: #fff;
  border: 1px solid #999;
}

.ab-upload {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}

.ab-file {
  display: none;
}

.ab-hint {
  font-size: 13px;
  color: #777;
}

.ab-tip {
  font-size: 12.5px;
  color: #777;
  line-height: 1.7;
  margin: 12px 0 0;
}
.ab-tip code {
  background: #f2f4f7;
  border-radius: 4px;
  padding: 1px 5px;
  font-size: 12px;
}

.ab-actions {
  margin-top: 14px;
  display: flex;
  gap: 10px;
}

.ab-btn {
  border: 1px solid #ddd;
  background: #fff;
  color: #333;
  border-radius: 8px;
  padding: 8px 18px;
  font-size: 14px;
  cursor: pointer;
}
.ab-btn:hover:not(:disabled) {
  border-color: #4a6cf7;
  color: #4a6cf7;
}
.ab-btn:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}
.ab-btn-primary {
  background: #4a6cf7;
  border-color: #4a6cf7;
  color: #fff;
}
.ab-btn-primary:hover:not(:disabled) {
  background: #3b5bdb;
  color: #fff;
}

.ab-board-wrap {
  display: flex;
  justify-content: center;
}

.ab-board {
  display: grid;
  grid-template-columns: repeat(15, 1fr);
  width: min(88vw, 460px);
  aspect-ratio: 1 / 1;
  background: #e8c98a;
  border-radius: 8px;
  padding: 6px;
  gap: 0;
  box-shadow: inset 0 0 0 1px #d4b072;
}

.ab-cell {
  position: relative;
  display: flex;
  align-items: center;
  justify-content: center;
  box-shadow: inset -1px -1px 0 rgba(160, 120, 60, 0.35);
}
.ab-cell.last {
  background: rgba(74, 108, 247, 0.18);
}

.ab-piece {
  width: 78%;
  height: 78%;
  border-radius: 50%;
  display: block;
}
.ab-piece.black {
  background: radial-gradient(circle at 35% 30%, #555, #111);
}
.ab-piece.white {
  background: radial-gradient(circle at 35% 30%, #fff, #cfcfcf);
  box-shadow: inset 0 0 0 1px #bbb;
}

.ab-result {
  margin-top: 16px;
  padding: 12px 14px;
  background: #f6f8ff;
  border-radius: 8px;
  font-size: 14px;
  color: #333;
}
.ab-reason {
  margin: 6px 0 0;
  font-size: 13px;
  color: #777;
}

.ab-live {
  text-align: center;
  color: #2e7d32;
  font-size: 13px;
}

.ab-alert {
  background: #fff5f5;
  border: 1px solid #ffd6d6;
  color: #c62828;
  border-radius: 8px;
  padding: 10px 14px;
  margin-bottom: 14px;
  font-size: 14px;
  cursor: pointer;
}

.ab-empty {
  text-align: center;
  color: #777;
  padding: 40px 20px;
}

@media (max-width: 640px) {
  .ab-page {
    padding: 16px 12px 80px;
  }
  .ab-header {
    flex-direction: column;
    gap: 10px;
  }
  .ab-header h1 {
    font-size: 22px;
  }
  .ab-seats {
    grid-template-columns: 1fr;
  }
  .ab-card {
    padding: 14px 15px;
  }
}
</style>
