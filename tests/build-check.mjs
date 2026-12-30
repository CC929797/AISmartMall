import { createRequire } from 'node:module'
import { fileURLToPath, pathToFileURL } from 'node:url'
import { gzipSync } from 'node:zlib'
import { join } from 'node:path'

// 直接使用各自锁文件安装的 Vite。构建留在内存中，避免覆盖仓库里已有的 dist。
export async function buildApp(app) {
  const root = fileURLToPath(new URL('../easymall-front-' + app + '/', import.meta.url))
  const require = createRequire(join(root, 'package.json'))
  const { build } = await import(pathToFileURL(require.resolve('vite')).href)
  const { output } = await build({
    root, logLevel: 'warn', envFile: false,
    define: { 'import.meta.env.VITE_DOMAIN': '""', 'import.meta.env.VITE_WS': '"/ws/"' },
    build: { write: false },
  })
  const files = new Map(output.map(o => [o.fileName, o]))
  if (!files.has('index.html')) throw new Error('缺少首页')
  const chunks = output.filter(o => o.type === 'chunk')
  const entry = chunks.find(o => o.isEntry && o.facadeModuleId?.endsWith('/index.html'))
  if (!entry) throw new Error('缺少入口脚本')
  // 只累计静态依赖，路由统计扣掉已随首屏加载的脚本。
  function graph(chunk, seen = new Set()) {
    if (!chunk || seen.has(chunk)) return seen
    seen.add(chunk)
    for (const name of chunk.imports) graph(files.get(name), seen)
    return seen
  }
  const initial = graph(entry)
  const sizes = new Map(chunks.map(c => [c, [Buffer.byteLength(c.code), gzipSync(c.code).length]]))
  function measure(group) {
    const total = i => group.reduce((n, c) => n + sizes.get(c)[i], 0)
    return { bytes: total(0), gzip: total(1) }
  }
  const routes = {}
  for (const c of chunks.filter(c => c.isDynamicEntry && c.facadeModuleId?.includes('/src/views/'))) {
    const name = c.facadeModuleId?.split('/src/').pop() || c.name
    routes[name] = measure([...graph(c)].filter(dep => !initial.has(dep)))
  }
  const largest = [...chunks].sort((a,b) => sizes.get(b)[0] - sizes.get(a)[0])[0]
  console.log(JSON.stringify({ app, initial: measure([...initial]), routes,
    largest: { name: largest.name, ...measure([largest]) } }))
  return files
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  for (const app of ['web', 'admin']) await buildApp(app)
}
