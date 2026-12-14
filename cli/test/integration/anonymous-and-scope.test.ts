import { createHash } from 'node:crypto'
import { existsSync, readdirSync } from 'node:fs'
import { mkdir, readFile, writeFile } from 'node:fs/promises'
import { join } from 'node:path'
import { afterEach, describe, expect, test } from 'bun:test'
import { strToU8, unzipSync, zipSync } from 'fflate'
import { createTempHome } from '../helpers/temp-env'
import { runCli } from '../helpers/run-cli'

/**
 * T-007 negative scenarios for the public contract (version 1).
 *
 * A local HTTP registry (Bun.serve, ephemeral port) implements the published /
 * unpublished split from docs/api/skillhub-packages.md so the real CLI process
 * is exercised end to end: anonymous reads of published content work,
 * unpublished versions fail with a clear error and leave nothing installed,
 * anonymous writes are refused, and the CLI never asks for or sends review /
 * manage scopes.
 */

function skillZip(): Uint8Array {
  return zipSync({
    'SKILL.md': strToU8('---\nname: example-template\ndescription: Synthetic example\nversion: 1.0.0\n---\n\n# Example\n'),
    'scripts/example.sh': strToU8('#!/bin/sh\necho example\n')
  })
}

interface RecordedRequest {
  method: string
  path: string
  search: string
  authorization: string | null
}

interface ServerOptions {
  /** Version selectors that exist only as non-published versions. */
  unpublishedVersions?: string[]
  /** When true, every published route answers 404 (skill has no published version). */
  noPublishedVersion?: boolean
  /** Accept any authenticated write; default refuses anonymous writes with 401. */
  rejectPublished?: boolean
}

function fingerprintOf(bytes: Uint8Array): string {
  const entries = unzipSync(bytes)
  const aggregate = createHash('sha256')
  for (const path of Object.keys(entries).sort()) {
    const fileHash = createHash('sha256').update(entries[path]!).digest('hex')
    aggregate.update(`${path}:${fileHash}\n`, 'utf8')
  }
  return `sha256:${aggregate.digest('hex')}`
}

function startRegistry(options: ServerOptions = {}) {
  const requests: RecordedRequest[] = []
  const zip = skillZip()
  const fingerprint = fingerprintOf(zip)
  const unpublished = new Set(options.unpublishedVersions ?? ['2.0.0'])
  const server = Bun.serve({
    port: 0,
    hostname: '127.0.0.1',
    async fetch(req) {
      const url = new URL(req.url)
      const path = url.pathname
      const authorization = req.headers.get('authorization')
      requests.push({ method: req.method, path, search: url.search, authorization })

      const denied = (status: 401 | 403 | 404, body: Record<string, unknown>) =>
        Response.json({ code: status, data: null, timestamp: '2026-01-01T00:00:00Z', requestId: 'req-test' , ...body }, { status })

      // --- Anonymous read: published search works ---------------------------
      if (path === '/api/cli/v1/skills/search' && req.method === 'GET') {
        return Response.json({
          code: 0,
          data: options.noPublishedVersion
            ? { items: [], total: 0, limit: 20 }
            : {
                items: [{ namespace: 'global', slug: 'example-template', latestVersion: '1.0.0', summary: 'Synthetic example' }],
                total: 1,
                limit: 20
              }
        })
      }

      // --- Resolve: published works, unpublished is 404/400 ---------------
      const resolveMatch = path.match(/^\/api\/cli\/v1\/skills\/([^/]+)\/([^/]+)\/resolve$/)
      if (resolveMatch && req.method === 'GET') {
        const version = url.searchParams.get('version')
        if (options.noPublishedVersion) {
          return denied(404, { msg: 'Skill not found: example-template' })
        }
        if (version && unpublished.has(version)) {
          return denied(404, { msg: 'Skill or version not found', errorCode: 'error.skill.version.notPublished' })
        }
        return Response.json({
          code: 0,
          data: {
            namespace: resolveMatch[1],
            slug: resolveMatch[2],
            version: version ?? '1.0.0',
            versionId: 1001,
            fingerprint,
            downloadUrl: `/api/cli/v1/skills/${resolveMatch[1]}/${resolveMatch[2]}/versions/${version ?? '1.0.0'}/download`
          }
        })
      }

      // --- Download: published returns ZIP, unpublished 403 no content -----
      const downloadMatch = path.match(/^\/api\/cli\/v1\/skills\/([^/]+)\/([^/]+)\/versions\/([^/]+)\/download$/)
      if (downloadMatch && req.method === 'GET') {
        if (options.noPublishedVersion || unpublished.has(downloadMatch[3]!)) {
          return denied(403, { msg: 'Access denied to skill: example-template' })
        }
        return new Response(zip as BodyInit, { status: 200, headers: { 'Content-Type': 'application/zip' } })
      }
      const downloadLatestMatch = path.match(/^\/api\/cli\/v1\/skills\/([^/]+)\/([^/]+)\/download$/)
      if (downloadLatestMatch && req.method === 'GET') {
        if (options.noPublishedVersion) {
          return denied(403, { msg: 'Access denied to skill: example-template' })
        }
        return new Response(zip as BodyInit, { status: 200, headers: { 'Content-Type': 'application/zip' } })
      }

      // --- Writes: anonymous publish is 401; a token without skill:submit 403
      if (path === '/api/cli/v1/skills/global/publish' && req.method === 'POST') {
        if (!authorization) {
          return denied(401, { msg: 'Authentication required', errorCode: 'error.auth.required' })
        }
        return denied(403, {
          msg: 'API token is missing required scope: skill:submit',
          errorCode: 'error.apiToken.scope.missing',
          errorArgs: ['skill:submit']
        })
      }

      // --- Review/admin routes are session-only: any API token is refused ---
      if (path.startsWith('/api/v1/reviews') || path.startsWith('/api/v1/admin/')) {
        return denied(authorization ? 403 : 401, { msg: authorization ? 'Forbidden' : 'Authentication required' })
      }

      if (path === '/api/cli/v1/auth/whoami' && req.method === 'GET') {
        if (!authorization) return denied(401, { msg: 'authentication failed' })
        return Response.json({
          code: 0,
          data: { handle: 'alice', displayName: 'Alice', capabilities: ['skill:read', 'skill:submit'] }
        })
      }

      return denied(404, { msg: 'not found' })
    }
  })
  return { url: `http://127.0.0.1:${server.port}`, server, requests }
}

let server: ReturnType<typeof startRegistry> | undefined
let dirs: string[] = []

afterEach(() => {
  server?.server.stop(true)
  server = undefined
  dirs = []
})

async function tempEnv() {
  const env = await createTempHome()
  dirs.push(env.home, env.cwd)
  const installRoot = join(env.cwd, 'skills')
  await mkdir(installRoot, { recursive: true })
  return { ...env, installRoot }
}

const runtimeEnv = (home: string) => ({ HOME: home, USERPROFILE: home })

function installedEntries(root: string): string[] {
  return existsSync(root) ? readdirSync(root) as string[] : []
}

describe('anonymous read of published template', () => {
  test('anonymous search lists the published template without any token', async () => {
    server = startRegistry()
    const env = await tempEnv()

    const result = await runCli(
      ['search', 'example', '--registry', server.url, '--json'],
      runtimeEnv(env.home)
    )

    expect(result.exitCode).toBe(0)
    const body = JSON.parse(result.stdout)
    expect(body.items).toEqual([
      { namespace: 'global', slug: 'example-template', latestVersion: '1.0.0', summary: 'Synthetic example' }
    ])
    // No authorization header was required or sent.
    const searchRequest = server.requests.find(request => request.path === '/api/cli/v1/skills/search')
    expect(searchRequest?.authorization).toBeNull()
  })

  test('anonymous install of the published version succeeds and records provenance', async () => {
    server = startRegistry()
    const env = await tempEnv()

    const result = await runCli(
      ['install', 'global/example-template', '--version', '1.0.0', '--dir', env.installRoot, '--registry', server.url],
      runtimeEnv(env.home)
    )

    expect(result.exitCode).toBe(0)
    expect(result.stdout).toContain('Installed global/example-template')
    const metaPath = join(env.installRoot, 'example-template', '.skillhub', 'metadata.json')
    const meta = JSON.parse(await readFile(metaPath, 'utf-8'))
    expect(meta).toMatchObject({ namespace: 'global', slug: 'example-template', version: '1.0.0' })
    expect(typeof meta.fingerprint).toBe('string')
    const resolveRequest = server.requests.find(request => request.path.endsWith('/resolve'))
    expect(resolveRequest?.authorization).toBeNull()
  })
})

describe('unpublished or draft version is refused without side effects', () => {
  test('install of an explicit unpublished version fails clearly and writes no files', async () => {
    server = startRegistry({ unpublishedVersions: ['2.0.0'] })
    const env = await tempEnv()

    const result = await runCli(
      ['install', 'global/example-template', '--version', '2.0.0', '--dir', env.installRoot, '--registry', server.url, '--json'],
      runtimeEnv(env.home)
    )

    expect(result.exitCode).not.toBe(0)
    const body = JSON.parse(result.stderr)
    expect(body.ok).toBe(false)
    expect(body.message).toContain('not found')
    expect(body.details).toMatchObject({ errorCode: 'error.skill.version.notPublished' })
    // No target directory, no inventory entry, no staging directories.
    expect(installedEntries(env.installRoot)).toEqual([])
    const staging = existsSync(env.installRoot)
      ? readdirSync(env.installRoot).filter((name: string) => name.startsWith('.example-template.install-'))
      : []
    expect(staging).toEqual([])
    const inventoryPath = join(env.home, '.skillhub', 'inventory.json')
    if (existsSync(inventoryPath)) {
      const inventory = JSON.parse(await readFile(inventoryPath, 'utf-8'))
      expect(inventory.records ?? []).toEqual([])
    }
  })

  test('install of a template with no published version fails and writes no files', async () => {
    server = startRegistry({ noPublishedVersion: true })
    const env = await tempEnv()

    const result = await runCli(
      ['install', 'global/example-template', '--dir', env.installRoot, '--registry', server.url],
      runtimeEnv(env.home)
    )

    expect(result.exitCode).not.toBe(0)
    expect(result.stderr).toContain('not found')
    expect(installedEntries(env.installRoot)).toEqual([])
  })

  test('direct download of an unpublished version is refused with 403 and no content', async () => {
    server = startRegistry({ unpublishedVersions: ['2.0.0'] })
    const env = await tempEnv()
    const { SkillHubClient } = await import('../../src/clients/skillhub-client')
    const client = new SkillHubClient(server.url, undefined)

    await expect(client.download('global', 'example-template', '2.0.0')).rejects.toMatchObject({
      exitCode: 2,
      httpStatus: 403,
      message: 'Access denied to skill: example-template'
    })
    // The refused response carries no archive and no files were written.
    expect(installedEntries(env.installRoot)).toEqual([])
  })
})

describe('anonymous write is rejected without asking for credentials in chat or argv', () => {
  test('anonymous publish is refused with a local auth error before any upload', async () => {
    server = startRegistry()
    const env = await tempEnv()
    const pkgDir = join(env.cwd, 'pkg')
    await mkdir(pkgDir, { recursive: true })
    await writeFile(join(pkgDir, 'SKILL.md'), '# Example\n')

    const result = await runCli(
      ['publish', pkgDir, '--namespace', 'global', '--registry', server.url],
      runtimeEnv(env.home)
    )

    expect(result.exitCode).toBe(2)
    expect(result.stderr).toContain('authentication required for publish')
    // The CLI must not invent a token or send an unauthenticated upload.
    expect(server.requests.filter(request => request.path === '/api/cli/v1/skills/global/publish')).toEqual([])
    // Guidance points at the login command, never at pasting a secret into argv.
    expect(result.stderr).toContain('skillhub login')
  })

  test('unauthenticated upload reaches a 401 and is reported as an auth failure, not retried', async () => {
    server = startRegistry()
    const env = await tempEnv()
    // Force the client to treat the upload as anonymous by exercising the client
    // directly: an explicit empty token still sends no Authorization header.
    const { SkillHubClient } = await import('../../src/clients/skillhub-client')
    const client = new SkillHubClient(server.url, undefined)
    const zip = new Blob([skillZip().slice().buffer], { type: 'application/zip' })
    await expect(client.publish('global', zip, 'PUBLIC', 'example-template.zip')).rejects.toMatchObject({
      exitCode: 2,
      httpStatus: 401
    })
    const publishRequests = server.requests.filter(request => request.path.endsWith('/publish'))
    expect(publishRequests).toHaveLength(1)
    expect(publishRequests[0]!.authorization).toBeNull()
    expect(installedEntries(env.installRoot)).toEqual([])
  })

  test('a token rejected for a missing scope surfaces the required scope and writes nothing', async () => {
    server = startRegistry()
    const env = await tempEnv()
    const { SkillHubClient } = await import('../../src/clients/skillhub-client')
    const client = new SkillHubClient(server.url, 'token-without-submit')
    const zip = new Blob([skillZip().slice().buffer], { type: 'application/zip' })
    await expect(client.publish('global', zip, 'PUBLIC', 'example-template.zip')).rejects.toMatchObject({
      exitCode: 2,
      httpStatus: 403,
      details: expect.objectContaining({
        errorCode: 'error.apiToken.scope.missing',
        errorArgs: ['skill:submit']
      })
    })
  })
})

describe('client token scopes never include review or manage capabilities', () => {
  test('the CLI help and command surface expose no review or reviewer-assignment command', async () => {
    const env = await tempEnv()
    const result = await runCli(['help', '--json'], runtimeEnv(env.home))
    expect(result.exitCode).toBe(0)
    const names: string[] = JSON.parse(result.stdout).commands.map((entry: { name: string }) => entry.name)
    for (const forbidden of ['review', 'approve', 'reject', 'reviewer', 'admin', 'manage']) {
      expect(names).not.toContain(forbidden)
    }
    // Publishing is the only write the client profile needs; no scope flags exist.
    const help = await runCli(['help', 'publish'], runtimeEnv(env.home))
    expect(help.exitCode).toBe(0)
    expect(help.stdout).not.toContain('--scope')
    expect(help.stdout).not.toContain('review')
  })

  test('publish sends only the skill:submit-capable client token, never review/manage scopes', async () => {
    server = startRegistry()
    const env = await tempEnv()
    const pkgDir = join(env.cwd, 'pkg')
    await mkdir(pkgDir, { recursive: true })
    await writeFile(join(pkgDir, 'SKILL.md'), '# Example\n')
    await runCli(['login', '--registry', server.url, '--token', 'client-token'], runtimeEnv(env.home))

    const result = await runCli(
      ['publish', pkgDir, '--namespace', 'global', '--registry', server.url, '--json'],
      runtimeEnv(env.home)
    )

    // Fake registry answers 403 for the publish (simulating a token without submit).
    expect(result.exitCode).toBe(2)
    const body = JSON.parse(result.stderr)
    expect(body.details.errorCode).toBe('error.apiToken.scope.missing')
    expect(body.details.errorArgs).toEqual(['skill:submit'])
    const publishRequest = server.requests.find(request => request.path === '/api/cli/v1/skills/global/publish')
    expect(publishRequest?.authorization).toBe('Bearer client-token')
    // No request carries a manage/review scope marker.
    expect(JSON.stringify(server.requests)).not.toContain('skill:manage')
    expect(JSON.stringify(server.requests)).not.toContain('review')
  })

  test('the CLI never sends review or admin requests in any normal command flow', async () => {
    server = startRegistry()
    const env = await tempEnv()

    await runCli(['search', 'example', '--registry', server.url], runtimeEnv(env.home))
    await runCli(
      ['install', 'global/example-template', '--version', '1.0.0', '--dir', env.installRoot, '--registry', server.url],
      runtimeEnv(env.home)
    )

    const forbidden = server.requests.filter(request =>
      request.path.startsWith('/api/v1/reviews') || request.path.startsWith('/api/v1/admin/'))
    expect(forbidden).toEqual([])
  })
})
