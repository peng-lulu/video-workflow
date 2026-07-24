// Mojibake 工具：修复数据库里被多重重编码的中文字符串
// 背景：之前 PowerShell 写入数据库时用错编码，导致 name/description/story 等字段
//      被当作 Latin-1 解码后再用 UTF-8 编码，产生 1~3 层 mojibake

/**
 * 反向 mojibake 修复
 * 把 JS 字符串的每个 code point 当 Latin-1 字节，再重新按 UTF-8 解码
 * 迭代直到结果含 CJK 字符或稳定（最多 5 次覆盖 5 层）
 *
 * @param {string} s - 可能是 mojibake 的字符串
 * @returns {string} - 修复后的字符串（如果是 ASCII 字符串则原样返回）
 *
 * @example
 * fixMojibake("æå¦")        // "捉妖"（单层 mojibake）
 * fixMojibake("Ã¦Ã¥")        // "林"（双层 mojibake）
 * fixMojibake("Ã£ÂÂÃ¥ÂÂ¤")   // "亲魔"（三层 mojibake）
 * fixMojibake("正常中文")     // "正常中文"（原样）
 * fixMojibake("捉妖")         // "捉妖"（原样，CJK 不修复）
 * fixMojibake("")            // ""
 * fixMojibake(null)          // null
 */
export function fixMojibake(s) {
  if (s == null || s === '') return s
  if (typeof s !== 'string') return s
  // 快速路径：纯 ASCII 字符串无需修复
  // eslint-disable-next-line no-control-regex
  if (/^[\x00-\x7f]*$/.test(s)) return s
  // 安全保护：含 CJK 字符的字符串已经是正常的，不修复
  // （避免破坏 "捉妖" 等正常中文字符 — 它们的 codepoint 在 U+4E00-U+9FFF 范围）
  if (/[\u4e00-\u9fff]/.test(s)) return s

  // 其他情况（纯 Latin-1 字符 "æå¦" / 含 Ã/Â 的 "Ã¦Ã¥"）尝试反向解码
  let cur = s
  for (let i = 0; i < 5; i++) {
    try {
      const bytes = new Uint8Array(cur.length)
      for (let j = 0; j < cur.length; j++) bytes[j] = cur.charCodeAt(j) & 0xff
      const decoded = new TextDecoder('utf-8', { fatal: false }).decode(bytes)
      if (decoded === cur) return cur
      // 解码出 CJK 字符，认为修复完成
      if (/[\u4e00-\u9fff]/.test(decoded)) return decoded
      cur = decoded
    } catch (_) {
      return cur
    }
  }
  return cur
}

/**
 * 深度修复对象里所有字符串字段（递归）
 * 用于修复整个 project 对象（name / description / story 等字段都可能被 mojibake）
 *
 * @param {object} obj - 任意 JS 对象
 * @returns {object} - 修复后的对象（不动原对象，返回新对象）
 */
export function fixMojibakeDeep(obj) {
  if (obj == null) return obj
  if (typeof obj === 'string') return fixMojibake(obj)
  if (Array.isArray(obj)) return obj.map(fixMojibakeDeep)
  if (typeof obj === 'object') {
    const out = {}
    for (const [k, v] of Object.entries(obj)) {
      out[k] = fixMojibakeDeep(v)
    }
    return out
  }
  return obj
}
