-- 对照脚本：合法但随机的落子。
-- 用途：验证「基准 AI 明显强于随机」这一条，避免基准脚本自身有问题
--       却看不出来（比如一直返回同一个非法点）。

local SIZE = 15
local EMPTY = 0

function move(state)
  local b = state.board
  local empties = {}
  for r = 1, SIZE do
    for c = 1, SIZE do
      if b[r][c] == EMPTY then
        empties[#empties + 1] = { r, c }
      end
    end
  end
  if #empties == 0 then return nil end
  local pick = empties[math.random(#empties)]
  return { row = pick[1], col = pick[2] }
end
