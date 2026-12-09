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
                <template v-if="canOperate">
                  {{ state.members[i - 1].ready ? '已准备' : '未准备' }}
                </template>
                <template v-else-if="state.members[i - 1].color">
                  {{ state.members[i - 1].color === 1 ? '执黑先行' : '执白后行' }}
                </template>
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

        <div class="ab-actions">
          <button
            class="ab-btn ab-btn-primary"
            :disabled="!myScriptName"
            @click="toggleReady"
          >
            {{ myReady ? '取消准备' : '准备' }}
          </button>
        </div>

        <div class="ab-divider"></div>

        <h3 class="ab-sub-title">没有脚本？</h3>
        <p class="ab-tip">
          点「复制提示词给 AI」，把内容粘给任意大模型，让它按接口写一个 Lua 脚本；
          也可以直接用下面的示例，一键填入。
        </p>
        <div class="ab-actions ab-actions-wrap">
          <button class="ab-btn ab-btn-accent" @click="copyPrompt">
            {{ copied ? '已复制 ✓' : '📋 复制提示词给 AI' }}
          </button>
          <button
            v-for="ex in examples"
            :key="ex.key"
            class="ab-btn"
            :disabled="uploading"
            :title="ex.desc"
            @click="useExample(ex)"
          >
            用示例：{{ ex.name }}
          </button>
        </div>

        <button class="ab-docs-toggle" @click="showDocs = !showDocs">
          {{ showDocs ? '收起接口文档 ▲' : '展开完整接口文档 ▼' }}
        </button>

        <div v-if="showDocs" class="ab-docs">
          <h4>必须实现的函数</h4>
          <pre class="ab-code">function move(state)
  return { row = 8, col = 8 }   -- 1-based，必须在 1..15
end</pre>

          <h4>state 字段</h4>
          <div class="ab-table-wrap">
            <table class="ab-table">
              <thead>
                <tr><th>字段</th><th>类型</th><th>说明</th></tr>
              </thead>
              <tbody>
                <tr>
                  <td><code>state.board</code></td><td>table</td>
                  <td>15×15 二维表，<code>board[row][col]</code>，下标 <b>1..15</b></td>
                </tr>
                <tr>
                  <td><code>state.me</code></td><td>number</td>
                  <td>本方执子：<b>1 黑 / 2 白</b></td>
                </tr>
                <tr>
                  <td><code>state.turn</code></td><td>number</td>
                  <td>已落子总数，第一手为 0</td>
                </tr>
                <tr>
                  <td><code>state.last</code></td><td>table / nil</td>
                  <td>
                    对手上一手 <code>{row, col}</code>；
                    <b>第一手时是 nil</b>，直接取 <code>.row</code> 会报错
                  </td>
                </tr>
                <tr>
                  <td><code>state.history</code></td><td>table</td>
                  <td>完整棋谱，每项 <code>{row, col, player}</code>，按时间顺序</td>
                </tr>
              </tbody>
            </table>
          </div>
          <p class="ab-tip">格子取值：<code>0</code> 空、<code>1</code> 黑、<code>2</code> 白。</p>

          <h4>返回值</h4>
          <ul class="ab-list">
            <li>返回 <code>{ row = r, col = c }</code>，坐标 <b>1-based</b>，范围 1..15</li>
            <li>必须落在空点上</li>
            <li>棋盘下满时返回 <code>nil</code></li>
          </ul>

          <h4>对局规则</h4>
          <ul class="ab-list">
            <li>15×15，黑棋先行；横竖斜任一方向连成 5 子或以上即胜</li>
            <li>无禁手规则</li>
            <li>每局随机分配黑白，不能假设自己先手</li>
          </ul>

          <h4>可用的函数</h4>
          <p class="ab-tip">
            只有 <code>base</code>、<code>table</code>、<code>string</code>、<code>math</code> 四个标准库。
            可以用 <code>log(...)</code> 输出调试信息（会显示在本页）。
          </p>
          <p class="ab-tip ab-warn-tip">
            <b>不可用</b>：<code>os</code> <code>io</code> <code>require</code>
            <code>dofile</code> <code>loadfile</code> <code>load</code>
            <code>print</code> <code>collectgarbage</code>。
            用 <code>print</code> 调试会直接报 <code>attempt to call a nil value</code>，请改用 <code>log</code>。
          </p>

          <h4>失败条件（任意一条立即判负）</h4>
          <ul class="ab-list">
            <li>脚本抛出错误</li>
            <li>单步思考超过 <b>200 毫秒</b></li>
            <li>内存占用超过 <b>64MB</b></li>
            <li>返回越界坐标，或落在已有棋子上</li>
          </ul>

          <h4>其它限制</h4>
          <ul class="ab-list">
            <li>单文件，不能 <code>require</code> 其它文件；脚本不超过 64K 字符</li>
            <li>脚本进程在整个对局期间存活，可以用全局变量跨手累积信息</li>
            <li>上传的脚本 30 分钟内有效，每人最多保留 5 份</li>
          </ul>
        </div>
      </section>

      <!-- 棋盘 -->
      <section v-if="showBoard" class="ab-card">
        <h2 class="ab-title">
          {{ state.phase === 'PLAYING' ? '对局进行中' : '对局结果' }}
          <span v-if="state.moveNo" class="ab-moveno">第 {{ state.moveNo }} 手</span>
        </h2>

        <p v-if="statusText" class="ab-status">{{ statusText }}</p>

        <div class="ab-play">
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

          <div class="ab-side">
            <div class="ab-side-title">着法记录</div>
            <div ref="moveList" class="ab-moves">
              <div v-for="m in moveRows" :key="m.no" class="ab-move">
                <span class="ab-move-no">{{ m.no }}</span>
                <span class="ab-stone" :class="m.color"></span>
                <span class="ab-move-name">{{ m.name }}</span>
                <span class="ab-move-pos">({{ m.row }},{{ m.col }})</span>
              </div>
              <div v-if="!moveRows.length" class="ab-move-empty">等待第一手…</div>
            </div>

            <template v-if="lastLogs.length">
              <div class="ab-side-title ab-side-title-gap">AI 输出（本手）</div>
              <div class="ab-logs">
                <div v-for="(l, i) in lastLogs" :key="i" class="ab-log-line">{{ l }}</div>
              </div>
            </template>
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
    </template>
  </div>
</template>

<script>
import { isLoggedIn, getAccessToken, authFetch } from '@/utils/auth'
import { AI_PROMPT, EXAMPLES } from '@/utils/aibattleGuide'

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
      closed: false,
      // 对局过程
      moves: [],
      lastLogs: [],
      logHistory: [],
      showDocs: false,
      copied: false,
      examples: EXAMPLES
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
    },
    /** 着法列表：每一手是谁、下的哪个点 */
    moveRows() {
      return this.moves.map((m, i) => {
        const member = (this.state.members || []).find((x) => x.color === m.player)
        return {
          no: i + 1,
          color: m.player === 1 ? 'black' : 'white',
          name: member ? member.username : (m.player === 1 ? '黑方' : '白方'),
          row: m.row,
          col: m.col
        }
      })
    },
    statusText() {
      if (this.state.phase !== 'PLAYING') return ''
      if (!this.moves.length) return '对局开始，等待第一手…'
      const lastMove = this.moves[this.moves.length - 1]
      const nextColor = lastMove.player === 1 ? 2 : 1
      const next = (this.state.members || []).find((m) => m.color === nextColor)
      return `第 ${this.moves.length} 手已落，等待 ${next ? next.username : '对手'} 思考…`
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
        if (msg.history) {
          // 重连或刷新后，用服务端棋谱重建着法列表
          this.moves = msg.history.map((m) => ({ row: m.row, col: m.col, player: m.player }))
        } else if (msg.phase === 'LOBBY' || msg.phase === 'READY') {
          this.moves = []
          this.lastLogs = []
          this.logHistory = []
        }
      } else if (msg.type === 'step') {
        this.onStep(msg)
      } else if (msg.type === 'error') {
        this.errorText = msg.message
      }
    },
    onStep(msg) {
      this.state.board = msg.board
      this.state.moveNo = msg.moveNo
      this.state.lastMove = { row: msg.row, col: msg.col }
      this.state.phase = 'PLAYING'

      // 只追加，避免重连后重复计数
      if (msg.moveNo === this.moves.length + 1) {
        this.moves.push({ row: msg.row, col: msg.col, player: msg.player })
      }
      this.lastLogs = msg.logs || []
      if (this.lastLogs.length) {
        this.logHistory = this.logHistory.concat(this.lastLogs).slice(-30)
      }
      this.$nextTick(this.scrollMovesToBottom)
    },
    scrollMovesToBottom() {
      const el = this.$refs.moveList
      if (el) el.scrollTop = el.scrollHeight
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
      if (this.$refs.fileInput) this.$refs.fileInput.value = ''
      if (!file) return
      await this.uploadFile(file)
    },
    /** 上传并自动选中；文件选择与「使用示例」共用 */
    async uploadFile(file) {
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
      }
    },
    /** 把内置示例当作文件上传，省得用户先存盘 */
    async useExample(ex) {
      if (this.uploading) return
      const file = new File([ex.code], ex.filename, { type: 'text/plain' })
      await this.uploadFile(file)
    },
    async copyPrompt() {
      try {
        await navigator.clipboard.writeText(AI_PROMPT)
        this.copied = true
        setTimeout(() => { this.copied = false }, 2500)
      } catch (e) {
        this.errorText = '浏览器不允许自动复制，请手动选中提示词复制'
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

/* ===== 对局过程：棋盘 + 着法记录 ===== */
.ab-play {
  display: grid;
  grid-template-columns: minmax(0, 1fr) 240px;
  gap: 18px;
  align-items: start;
}

.ab-play .ab-board {
  width: 100%;
  max-width: 420px;
}

.ab-side {
  display: flex;
  flex-direction: column;
  min-width: 0;
}

.ab-side-title {
  font-size: 12.5px;
  color: #666;
  font-weight: 600;
  margin-bottom: 6px;
}

.ab-side-title-gap {
  margin-top: 12px;
}

.ab-moves {
  max-height: 320px;
  overflow-y: auto;
  border: 1px solid #eee;
  border-radius: 8px;
  background: #fcfcfc;
  padding: 4px 8px;
}

.ab-move {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 3px 0;
  border-bottom: 1px dashed #f0f0f0;
  font-size: 13px;
}
.ab-move:last-child {
  border-bottom: none;
}

.ab-move-no {
  width: 20px;
  text-align: right;
  color: #aaa;
  font-variant-numeric: tabular-nums;
  flex: none;
}

.ab-move-name {
  flex: 1;
  min-width: 0;
  color: #333;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.ab-move-pos {
  color: #666;
  font-variant-numeric: tabular-nums;
  flex: none;
}

.ab-move-empty {
  color: #aaa;
  text-align: center;
  padding: 18px 0;
  font-size: 13px;
}

.ab-logs {
  max-height: 150px;
  overflow-y: auto;
  background: #f7f9ff;
  border: 1px solid #e6ecff;
  border-radius: 8px;
  padding: 6px 8px;
}

.ab-log-line {
  font-family: ui-monospace, Menlo, Consolas, monospace;
  font-size: 11.5px;
  color: #4a5568;
  line-height: 1.6;
  word-break: break-all;
}

.ab-status {
  margin: 0 0 12px;
  font-size: 13px;
  color: #3b5bdb;
  background: #f2f5ff;
  border-radius: 6px;
  padding: 6px 10px;
}

/* ===== 接口文档 ===== */
.ab-divider {
  height: 1px;
  background: #f0f0f0;
  margin: 16px 0;
}

.ab-sub-title {
  font-size: 13.5px;
  margin: 0 0 6px;
  color: #2c3e50;
}

.ab-actions-wrap {
  flex-wrap: wrap;
}

.ab-btn-accent {
  background: #2e7d32;
  border-color: #2e7d32;
  color: #fff;
}
.ab-btn-accent:hover:not(:disabled) {
  background: #256428;
  color: #fff;
}

.ab-docs-toggle {
  margin-top: 14px;
  background: none;
  border: none;
  color: #4a6cf7;
  font-size: 13px;
  cursor: pointer;
  padding: 4px 0;
}
.ab-docs-toggle:hover {
  text-decoration: underline;
}

.ab-docs {
  margin-top: 10px;
  border-top: 1px solid #f0f0f0;
  padding-top: 4px;
}

.ab-docs h4 {
  font-size: 13.5px;
  margin: 16px 0 6px;
  color: #2c3e50;
}

.ab-code {
  background: #f6f8fa;
  border-radius: 8px;
  padding: 10px 12px;
  font-size: 12px;
  line-height: 1.6;
  overflow-x: auto;
  margin: 0;
}

.ab-table-wrap {
  overflow-x: auto;
}

.ab-table {
  width: 100%;
  border-collapse: collapse;
  font-size: 12.5px;
}
.ab-table th,
.ab-table td {
  text-align: left;
  padding: 6px 8px;
  border-bottom: 1px solid #f0f0f0;
  vertical-align: top;
}
.ab-table th {
  background: #fafafa;
  color: #666;
  font-weight: 600;
  white-space: nowrap;
}

.ab-list {
  margin: 6px 0;
  padding-left: 20px;
  font-size: 12.5px;
  color: #555;
  line-height: 1.9;
}

.ab-tip code,
.ab-list code,
.ab-table code {
  background: #f2f4f7;
  border-radius: 4px;
  padding: 1px 5px;
  font-size: 12px;
}

.ab-warn-tip {
  background: #fffaf0;
  border-radius: 6px;
  padding: 8px 10px;
  color: #8a6d3b;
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
  /* 棋盘与着法记录在手机上改为上下排列 */
  .ab-play {
    grid-template-columns: minmax(0, 1fr);
  }
  .ab-moves {
    max-height: 220px;
  }
}
</style>
