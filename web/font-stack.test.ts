import { readFileSync, existsSync } from 'node:fs'

import { describe, expect, it } from 'vitest'

/**
 * macOS font-fallback guard: the general UI font cannot start with CJK faces,
 * because PingFang SC and Hiragino Sans GB render Cyrillic with full-width
 * glyphs on macOS (spaced-out Russian text) even though the fonts are present.
 * The vendored Inter must come first and must ship cyrillic subsets, so
 * Cyrillic never falls through to the CJK fallbacks.
 */
const here = new URL('./', import.meta.url)
const indexCss = readFileSync(new URL('src/index.css', here), 'utf8')
const fontsCss = readFileSync(new URL('public/fonts/fonts.css', here), 'utf8')
const fontsDir = new URL('public/fonts/', here)

function extractFontStack() {
  const match = indexCss.match(/--font-sans:\s*([^;]+);/)
  if (!match) throw new Error('--font-sans not found in index.css')
  return match[1].split(',').map((family) => family.trim().replace(/^'(.*)'$/, '$1').replace(/^"(.*)"$/, '$1'))
}

function interFaces() {
  const faces: Array<{ weight: string; subset: string; src: string }> = []
  const regex = /@font-face\s*\{([^}]+)\}/g
  let match: RegExpExecArray | null
  while ((match = regex.exec(fontsCss)) !== null) {
    const block = match[1]
    const family = block.match(/font-family:\s*['"]?([^'";]+)['"]?/)
    const weight = block.match(/font-weight:\s*([\d]+)/)
    const src = block.match(/url\(['"]([^'"]+)['"]\)/)
    if (family?.[1] === 'Inter' && weight && src) {
      const subsetMatch = src[1].match(/^inter-(cyrillic(?:-ext)?)/)
      faces.push({
        weight: weight[1],
        subset: subsetMatch?.[1] ?? '',
        src: src[1],
      })
    }
  }
  return faces
}

describe('font stack protects Cyrillic from CJK fallbacks', () => {
  it('starts --font-sans with the vendored latin+cyrillic Inter, with CJK faces last', () => {
    const stack = extractFontStack()
    expect(stack[0]).toBe('Inter')
    const firstCjk = stack.findIndex((family) =>
      ['PingFang SC', 'Hiragino Sans GB', 'Microsoft YaHei', 'Noto Sans SC'].includes(family))
    const lastSystem = Math.max(
      stack.indexOf('-apple-system') === -1 ? 1 : stack.indexOf('-apple-system'),
      stack.indexOf('Segoe UI'),
    )
    // System Latin/Cyrillic faces must all sit before any CJK face.
    expect(firstCjk).toBeGreaterThan(lastSystem)
    // Every CJK face stays in the CJK tail.
    for (const family of ['PingFang SC', 'Hiragino Sans GB', 'Microsoft YaHei', 'Noto Sans SC']) {
      expect(stack.indexOf(family)).toBeGreaterThanOrEqual(firstCjk)
    }
  })

  it('ships cyrillic and cyrillic-ext subsets for all supported Inter weights and every woff2 exists', () => {
    const faces = interFaces()
    for (const weight of ['400', '500', '600', '700']) {
      for (const subset of ['cyrillic', 'cyrillic-ext']) {
        const face = faces.find((item) => item.weight === weight && item.subset === subset)
        expect(face, `Inter ${weight} ${subset} face`).toBeTruthy()
        expect(existsSync(new URL(face!.src, fontsDir)), `${face!.src} exists`).toBe(true)
        expect(face!.src.endsWith('.woff2')).toBe(true)
      }
    }
  })

  it('keeps JetBrains Mono first in --font-mono and covers Cyrillic code in the mono stack', () => {
    const mono = indexCss.match(/--font-mono:\s*([^;]+);/)?.[1] ?? ''
    expect(mono.startsWith("'JetBrains Mono'")).toBe(true)
    expect(existsSync(new URL('jetbrains-mono-cyrillic-400-normal.woff2', fontsDir))).toBe(true)
    expect(existsSync(new URL('jetbrains-mono-cyrillic-ext-400-normal.woff2', fontsDir))).toBe(true)
    expect(existsSync(new URL('jetbrains-mono-cyrillic-500-normal.woff2', fontsDir))).toBe(true)
    expect(existsSync(new URL('jetbrains-mono-cyrillic-ext-500-normal.woff2', fontsDir))).toBe(true)
  })
})
