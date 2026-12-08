#!/usr/bin/env node

const fs = require('fs')
const path = require('path')

const CHUNK_REL_PATH_PATTERN = /^chunks\/\d{4}-[a-zA-Z0-9._-]+\.md$/

function resolveWithin(baseDir, targetPath) {
  const resolvedBase = path.resolve(baseDir)
  const resolvedTarget = path.resolve(resolvedBase, targetPath)
  const relative = path.relative(resolvedBase, resolvedTarget)
  if (
    relative.startsWith('..') ||
    path.isAbsolute(relative) ||
    (resolvedTarget !== resolvedBase && !resolvedTarget.startsWith(resolvedBase + path.sep))
  ) {
    throw new Error(`路径越出允许目录: ${targetPath}`)
  }
  return resolvedTarget
}

function main() {
  const reportDirArg = process.argv[2]
  const outputArg = process.argv[3]

  if (!reportDirArg) {
    console.error('用法: node scripts/report-chunks/render-report.js <reportDir> [outputFile]')
    process.exit(1)
  }

  const workRoot = process.cwd()
  const reportDir = resolveWithin(workRoot, reportDirArg)
  const manifestPath = resolveWithin(reportDir, 'manifest.json')

  if (!fs.existsSync(manifestPath)) {
    console.error(`manifest 不存在: ${manifestPath}`)
    process.exit(1)
  }

  const manifest = JSON.parse(fs.readFileSync(manifestPath, 'utf8'))
  const merged = manifest.chunks
    .slice()
    .sort((a, b) => a.seq - b.seq)
    .map(chunk => {
      if (typeof chunk.file !== 'string' || !CHUNK_REL_PATH_PATTERN.test(chunk.file) || chunk.file.includes('..')) {
        throw new Error(`非法分片路径: ${chunk.file}`)
      }
      const chunkPath = resolveWithin(reportDir, chunk.file)
      return fs.readFileSync(chunkPath, 'utf8').trim()
    })
    .join('\n\n') + '\n'

  if (outputArg) {
    const outputPath = resolveWithin(workRoot, outputArg)
    fs.mkdirSync(path.dirname(outputPath), { recursive: true })
    fs.writeFileSync(outputPath, merged, 'utf8')
    console.log(`rendered: ${outputPath}`)
    return
  }

  process.stdout.write(merged)
}

main()
