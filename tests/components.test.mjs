import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync, readdirSync } from 'node:fs'
import { join } from 'node:path'
import { fileURLToPath } from 'node:url'

// 两端已切换为按需注册，防止新增页面的组件遗漏到浏览器运行时才被发现。
for (const app of ['web', 'admin']) {
  test(app + ' 的 Element Plus 模板组件均已注册或局部导入', () => {
    const root = fileURLToPath(new URL('../easymall-front-' + app + '/src/', import.meta.url))
    const main = readFileSync(join(root, 'main.js'), 'utf8')
    const registered = new Set(main.match(/const components\s*=\s*\[([^\]]+)\]/)?.[1].match(/\bEl\w+/g))
    assert.ok(registered.size > 0)
    const missing = []
    for (const file of readdirSync(root, { recursive: true }).filter(name => name.endsWith('.vue'))) {
      const source = readFileSync(join(root, file), 'utf8').replace(/<!--[\s\S]*?-->/g, '')
      const local = source.match(/import\s*\{[^}]*\}\s*from\s*['"]element-plus['"]/g) ?? []
      const imports = new Set(local.join(' ').match(/\bEl\w+/g))
      for (const [, tag] of source.matchAll(/<(el-[a-z0-9-]+|El[A-Z]\w*)\b/g)) {
        const name = tag.replace(/^el-/, 'El-').replace(/-([a-z])/g, (_, c) => c.toUpperCase())
        if (!registered.has(name) && !imports.has(name)) missing.push(file + ' ' + tag)
      }
      if (/\bv-loading\b/.test(source) && !registered.has('ElLoading')) missing.push(file + ' v-loading')
    }
    assert.deepEqual(missing, [])
  })
}
