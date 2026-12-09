/**
 * AI 对战：给玩家看的 API 说明、可直接复制给大模型的提示词、示例脚本。
 *
 * 单独放一个模块而不是塞进 .vue，是因为提示词本身有大几十行，
 * 混在模板里既难读也容易被误改。
 */

/** 一键复制的提示词：自带完整契约，粘给任意大模型就能产出能跑的脚本 */
export const AI_PROMPT = `你是一个五子棋 AI 的实现者。请用 Lua 5.1 写一个可以下棋的脚本。

## 运行环境
- 脚本跑在受限沙箱里，只有 base、table、string、math 四个标准库。
- 禁止使用：os、io、luajava、debug、package、require、dofile、loadfile、load、loadstring、collectgarbage、print。
- 需要输出调试信息时用 log(...)，例如 log("eval", score)。每步最多 20 条、每条最多 200 字符。
- 脚本是单个文件，不能 require 其它文件。
- 整个脚本必须不超过 64K 字符。

## 必须实现的函数
\`\`\`lua
function move(state)
  -- 返回一个空点
  return { row = 8, col = 8 }
end
\`\`\`

## state 字段
| 字段 | 类型 | 说明 |
| --- | --- | --- |
| state.board | table | 15x15 二维表，board[row][col]，下标 1..15 |
| state.me | number | 本方执子：1 = 黑，2 = 白 |
| state.turn | number | 已经落子的总数，第一手为 0 |
| state.last | table 或 nil | 对手上一手 { row, col }；第一手时为 nil |
| state.history | table | 完整棋谱，每项 { row, col, player }，按时间顺序 |

board 单元格取值：0 = 空，1 = 黑，2 = 白。

## 返回约定
- 返回 { row = r, col = c }，坐标是 1-based，必须在 1..15 之内。
- 返回的点必须是空点。
- 棋盘下满时返回 nil 表示无棋可下。

## 对局规则
- 15x15 棋盘，黑棋先行。
- 横、竖、两条对角线任意方向连成 5 子或以上即获胜（无禁手规则）。
- 你执黑或执白都有可能，每局随机，不能假设自己先手。

## 失败条件（任意一条都会立刻判负）
- 脚本抛出错误。
- 单步执行超过 200 毫秒。
- 内存占用超过 64MB。
- 返回越界坐标或已有棋子的位置。

## 常见错误
1. 写成 0-based 下标，导致越界判负。全部用 1..15。
2. 直接访问 state.last.row，但第一手时 state.last 是 nil，会报错。
3. 用 print 调试，print 已被禁用，会报 attempt to call a nil value。改用 log。
4. 同一进程里跨手保存状态是允许的（脚本进程在整个对局期间存活），可以用全局变量累积信息，但不要依赖它做正确性判断。
5. 不要写死第一步坐标后再用同一套 0-based 逻辑。

## 输出要求
只输出完整的 Lua 代码，放在一个代码块里，不要额外的解释文字。
代码必须能直接保存为 .lua 文件使用。`

/** 示例脚本：可直接填入并上传 */
export const EXAMPLES = [
  {
    key: 'random',
    name: '随机合法落子',
    filename: 'example-random.lua',
    desc: '最短的可运行脚本，用来验证接口是否接通。',
    code: `-- 示例 1：随机挑一个空点
-- 作用：验证脚本能被加载、能落子、不会判负。
local SIZE = 15

function move(state)
  local b = state.board
  local empties = {}
  for r = 1, SIZE do
    for c = 1, SIZE do
      if b[r][c] == 0 then
        empties[#empties + 1] = { r, c }
      end
    end
  end
  if #empties == 0 then return nil end
  local pick = empties[math.random(#empties)]
  return { row = pick[1], col = pick[2] }
end
`
  },
  {
    key: 'greedy',
    name: '贪心估值',
    filename: 'example-greedy.lua',
    desc: '对每个空点估算「自己下」和「对手下」的价值，取最高分。比随机强得多。',
    code: `-- 示例 2：单层贪心
-- 对每个空点估算：自己落在这里的价值 + 对手落在这里的价值（略打折），取最高分。
local SIZE = 15
local DIRS = { {1, 0}, {0, 1}, {1, 1}, {1, -1} }

-- 连子数 -> 分值。活棋（两头空）远强于被堵的棋。
local SCORE = { [1] = 10, [2] = 100, [3] = 1000, [4] = 10000, [5] = 1000000 }

local function inBoard(r, c)
  return r >= 1 and r <= SIZE and c >= 1 and c <= SIZE
end

-- 假设在 (row, col) 落 p 子，单方向上的价值
local function dirScore(b, row, col, p, dr, dc)
  local count = 1
  local openEnds = 0

  for dir = 1, 2 do
    local sign = (dir == 1) and 1 or -1
    local step = 0
    while step < 5 do
      local r = row + dr * sign * (step + 1)
      local c = col + dc * sign * (step + 1)
      if not inBoard(r, c) then break end
      if b[r][c] == p then
        count = count + 1
        step = step + 1
      else
        if b[r][c] == 0 then openEnds = openEnds + 1 end
        break
      end
    end
  end

  if count >= 5 then return 1000000 end
  local base = SCORE[count] or 0
  -- 两头都空算满价，一头空打三折，两头都堵基本没有价值
  if openEnds == 2 then return base
  elseif openEnds == 1 then return base * 0.3
  else return 1 end
end

local function posScore(b, row, col, p)
  local total = 0
  for i = 1, #DIRS do
    total = total + dirScore(b, row, col, p, DIRS[i][1], DIRS[i][2])
  end
  return total
end

function move(state)
  local b = state.board
  local me = state.me
  local opp = (me == 1) and 2 or 1

  -- 空盘抢天元（1-based 的中心是 8,8）
  if state.turn == 0 then
    return { row = 8, col = 8 }
  end

  local bestScore = -1
  local bestR, bestC = nil, nil

  for r = 1, SIZE do
    for c = 1, SIZE do
      if b[r][c] == 0 then
        local mine = posScore(b, r, c, me)
        local theirs = posScore(b, r, c, opp) * 0.9
        local total = mine + theirs
        if total > bestScore then
          bestScore = total
          bestR, bestC = r, c
        end
      end
    end
  end

  if bestR == nil then return nil end
  log("选择", bestR, bestC, "分数", math.floor(bestScore))
  return { row = bestR, col = bestC }
end
`
  }
]
