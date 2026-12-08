-- ============================================================
-- 基准 AI（baseline）：与服务器现有 Java 版 GomokuAI 同构的单层贪心
-- ============================================================
-- 用途：作为「玩家必须打赢的最低标准」与沙箱回归测试的固定对手。
-- 强度定位：会抓五连、会堵四连、会看活三，但看不见跳形、不做任何搜索。
--
-- 坐标系：全部 1-based（Lua 原生习惯）。
--   state.board[row][col]，row/col ∈ 1..15
--   返回 { row = r, col = c }，同样是 1..15
-- ============================================================

local SIZE = 15
local EMPTY, BLACK, WHITE = 0, 1, 2

-- 棋型权重，与 Java 版逐项对齐
local FIVE   = 1000000
local LIVE4  = 100000
local RUSH4  = 10000
local LIVE3  = 5000
local SLEEP3 = 500
local LIVE2  = 200
local SLEEP2 = 50
local LIVE1  = 10

local DEFENSE = 0.95

local DIRS = { {1, 0}, {0, 1}, {1, 1}, {1, -1} }

local function scoreLine(count, openA, openB)
  if count >= 5 then return FIVE end
  local both = openA and openB
  if count == 4 then
    if both then return LIVE4 else return RUSH4 end
  elseif count == 3 then
    if both then return LIVE3 else return SLEEP3 end
  elseif count == 2 then
    if both then return LIVE2 else return SLEEP2 end
  elseif count == 1 then
    if both then return LIVE1 else return 0 end
  end
  return 0
end

local function inBounds(r, c)
  return r >= 1 and r <= SIZE and c >= 1 and c <= SIZE
end

-- 评估在 (row, col) 落 p 子后，单方向 dr/dc 上的价值
local function evalDir(b, row, col, p, dr, dc)
  local posCount = 0
  for i = 1, 4 do
    local r, c = row + dr * i, col + dc * i
    if inBounds(r, c) and b[r][c] == p then
      posCount = posCount + 1
    else
      break
    end
  end
  local pr, pc = row + dr * (posCount + 1), col + dc * (posCount + 1)
  local posOpen = inBounds(pr, pc) and b[pr][pc] == EMPTY

  local negCount = 0
  for i = 1, 4 do
    local r, c = row - dr * i, col - dc * i
    if inBounds(r, c) and b[r][c] == p then
      negCount = negCount + 1
    else
      break
    end
  end
  local nr, nc = row - dr * (negCount + 1), col - dc * (negCount + 1)
  local negOpen = inBounds(nr, nc) and b[nr][nc] == EMPTY

  return scoreLine(posCount + negCount + 1, posOpen, negOpen)
end

local function evalPos(b, row, col, p)
  local s = 0
  for d = 1, #DIRS do
    s = s + evalDir(b, row, col, p, DIRS[d][1], DIRS[d][2])
  end
  return s
end

--------------------------------------------------------------------------------

local function isBoardEmpty(b)
  for r = 1, SIZE do
    local row = b[r]
    for c = 1, SIZE do
      if row[c] ~= EMPTY then return false end
    end
  end
  return true
end

--- 主入口：沙箱唯一要求的函数
-- @param state { board, me, turn, last }
-- @return { row = r, col = c } 或 nil
function move(state)
  local b = state.board

  -- 空盘抢天元（Java 版是 0-based 的 (7,7)，这里对应 1-based 的 (8,8)）
  if isBoardEmpty(b) then
    return { row = 8, col = 8 }
  end

  local me = state.me
  local opp = (me == BLACK) and WHITE or BLACK

  local bestScore = -1
  local bestR, bestC = nil, nil

  for r = 1, SIZE do
    local row = b[r]
    for c = 1, SIZE do
      if row[c] == EMPTY then
        local attack = evalPos(b, r, c, me)
        local defense = evalPos(b, r, c, opp)
        local score = attack + defense * DEFENSE
        if score > bestScore then
          bestScore = score
          bestR, bestC = r, c
        end
      end
    end
  end

  if bestR == nil then return nil end
  return { row = bestR, col = bestC }
end
