// =========================================================
// COST OT AGENT – chạy trên máy Windows host (không phải trong Docker)
//
// Vì sao cần: BE chạy trong container Linux, không đọc được share \\192.168.0.6
// và không chạy được robocopy. Agent này nhận lệnh từ BE rồi chạy copy.cmd
// (robocopy file OT về D:\Viet\Backlog\cost-ot, thư mục container bind-mount).
//
//   GET  /health -> { ok: true }
//   POST /copy   -> chạy copy.cmd, trả { ok, copied, exitCode, durationMs, message }
//
// An toàn:
//   - Chỉ nghe 127.0.0.1 → máy khác trong LAN không gọi được; container gọi qua host.docker.internal.
//   - Chỉ chạy đúng 1 file copy.cmd cố định, không nhận tham số từ request.
//   - 1 lần copy tại 1 thời điểm; nhiều request cùng lúc dùng chung kết quả.
//   - Vừa copy xong (< COOLDOWN_MS) thì trả lại kết quả cũ, không copy lại.
//
// Không cần package npm. Chạy: node agent.js  (cài tự khởi động: install.cmd)
// =========================================================

'use strict'

const http = require('http')
const fs = require('fs')
const path = require('path')
const { spawn } = require('child_process')

const PORT = Number(process.env.COST_OT_AGENT_PORT || 9110)
const HOST = '127.0.0.1'
const COPY_CMD = process.env.COST_OT_COPY_CMD || 'D:\\Viet\\Backlog\\cost-ot\\copy.cmd'
const COPY_TIMEOUT_MS = 90_000
const COOLDOWN_MS = 20_000
const LOG_FILE = path.join(__dirname, 'agent.log')
const LOG_MAX_BYTES = 1024 * 1024

function log(message) {
  const line = `${new Date().toISOString()} ${message}\n`
  try {
    if (fs.existsSync(LOG_FILE) && fs.statSync(LOG_FILE).size > LOG_MAX_BYTES) {
      fs.renameSync(LOG_FILE, LOG_FILE + '.1')
    }
    fs.appendFileSync(LOG_FILE, line)
  } catch {
    // ghi log lỗi không làm hỏng việc copy
  }
  process.stdout.write(line)
}

// robocopy: 0 = không có gì đổi, 1 = đã chép file, 2–7 = có khác biệt nhưng không lỗi, >= 8 = lỗi
function describe(exitCode) {
  if (exitCode === 0) return 'File trên server chưa đổi, giữ bản đang có.'
  if (exitCode === 1) return 'Đã chép file mới từ server.'
  if (exitCode > 1 && exitCode < 8) return `robocopy xong (mã ${exitCode}).`
  return `robocopy lỗi (mã ${exitCode}) – kiểm tra share \\\\192.168.0.6 và quyền tài khoản chạy agent.`
}

let running = null   // Promise<kết quả> khi đang copy
let last = null      // { at, result }

function runCopy() {
  return new Promise((resolve) => {
    const start = Date.now()
    let done = false

    // cmd /d /c "<copy.cmd>": đường dẫn cố định, không ghép chuỗi từ request
    const child = spawn('cmd.exe', ['/d', '/c', COPY_CMD], {
      cwd: path.dirname(COPY_CMD),
      windowsHide: true,
      stdio: 'ignore',
    })

    const finish = (result) => {
      if (done) return
      done = true
      clearTimeout(timer)
      result.durationMs = Date.now() - start
      log(`copy exit=${result.exitCode} ok=${result.ok} ${result.durationMs}ms`)
      resolve(result)
    }

    const timer = setTimeout(() => {
      child.kill()
      finish({ ok: false, copied: false, exitCode: -1, message: `Quá ${COPY_TIMEOUT_MS / 1000}s chưa copy xong.` })
    }, COPY_TIMEOUT_MS)

    child.on('error', (err) => {
      finish({ ok: false, copied: false, exitCode: -1, message: `Không chạy được copy.cmd (${err.code || err.message}).` })
    })

    child.on('exit', (code) => {
      const exitCode = code == null ? -1 : code
      const ok = exitCode >= 0 && exitCode < 8
      finish({ ok, copied: ok && (exitCode & 1) === 1, exitCode, message: describe(exitCode) })
    })
  })
}

async function copyOnce() {
  if (running) return running

  if (last && last.result.ok && Date.now() - last.at < COOLDOWN_MS) {
    return { ...last.result, cached: true }
  }

  running = runCopy()
  try {
    const result = await running
    last = { at: Date.now(), result }
    return result
  } finally {
    running = null
  }
}

function send(res, status, body) {
  const json = JSON.stringify(body)
  res.writeHead(status, { 'Content-Type': 'application/json; charset=utf-8', 'Content-Length': Buffer.byteLength(json) })
  res.end(json)
}

const server = http.createServer(async (req, res) => {
  // bỏ body (nếu có), không đọc
  req.resume()

  try {
    if (req.method === 'GET' && req.url === '/health') {
      return send(res, 200, { ok: true, copyCmd: path.basename(COPY_CMD) })
    }
    if (req.method === 'POST' && req.url === '/copy') {
      const result = await copyOnce()
      return send(res, 200, result)
    }
    return send(res, 404, { ok: false, message: 'Not found' })
  } catch (err) {
    log(`error ${err && err.message}`)
    return send(res, 500, { ok: false, message: 'Agent lỗi.' })
  }
})

server.on('error', (err) => {
  if (err.code === 'EADDRINUSE') {
    // đã có 1 agent đang chạy (task khởi động lại / chạy tay 2 lần) → thoát êm
    log(`port ${PORT} đang được dùng – agent khác đã chạy, thoát.`)
    process.exit(0)
  }
  log(`server error ${err.message}`)
  process.exit(1)
})

if (!fs.existsSync(COPY_CMD)) {
  log(`[CẢNH BÁO] không thấy ${COPY_CMD}`)
}

server.listen(PORT, HOST, () => {
  log(`cost-ot agent nghe http://${HOST}:${PORT} – copy.cmd: ${COPY_CMD}`)
})
