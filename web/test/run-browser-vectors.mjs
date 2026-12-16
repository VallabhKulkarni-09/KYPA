#!/usr/bin/env node
// Runs web/test/crypto-vectors.html in a real headless Chromium/Chrome using
// WebCrypto, driven over Chrome DevTools Protocol via --remote-debugging-pipe.
// No npm dependencies. Requires a system Chrome/Chromium binary or CHROME_BIN.

import { createServer } from 'node:http';
import { existsSync, readFileSync } from 'node:fs';
import { dirname, extname, join, normalize, resolve, sep } from 'node:path';
import { fileURLToPath } from 'node:url';
import { delay, evaluate, findBrowser, withBrowser } from './browser-harness.mjs';

const HERE = dirname(fileURLToPath(import.meta.url));
const ROOT = resolve(HERE, '../..');
const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
};

function startServer() {
  const server = createServer((req, res) => {
    try {
      if (req.method !== 'GET' && req.method !== 'HEAD') {
        res.writeHead(405);
        res.end('method not allowed');
        return;
      }
      const url = new URL(req.url, 'http://127.0.0.1');
      const relative = decodeURIComponent(url.pathname).replace(/^\/+/u, '');
      const filePath = normalize(join(ROOT, relative));
      if (filePath !== ROOT && !filePath.startsWith(ROOT + sep)) {
        res.writeHead(403);
        res.end('forbidden');
        return;
      }
      if (!existsSync(filePath)) {
        res.writeHead(404);
        res.end('not found');
        return;
      }
      const body = readFileSync(filePath);
      res.writeHead(200, {
        'Content-Type': MIME[extname(filePath)] ?? 'application/octet-stream',
        'Cache-Control': 'no-store',
      });
      if (req.method === 'HEAD') res.end();
      else res.end(body);
    } catch (error) {
      res.writeHead(500);
      res.end(String(error));
    }
  });
  return new Promise((resolveReady, reject) => {
    server.once('error', reject);
    server.listen(0, '127.0.0.1', () => resolveReady(server));
  });
}

async function runBrowser(binary, url) {
  return withBrowser(binary, url, async ({ cdp, sessionId }) => {
    const deadline = Date.now() + 60000;
    while (Date.now() < deadline) {
      let text;
      try {
        text = await evaluate(cdp, sessionId, "document.getElementById('result')?.textContent ?? ''");
      } catch {
        text = undefined;
      }
      if (typeof text === 'string' && text.startsWith('NM_VECTOR_RESULT:')) {
        const value = text.slice('NM_VECTOR_RESULT:'.length).trim();
        if (value !== 'WAITING' && value.length > 0) {
          if (!value.startsWith('PASS')) {
            throw new Error(
              `Browser vector test failed: ${value}${cdp.exceptionText()}\nstderr:\n${cdp.stderr.slice(-2000)}`,
            );
          }
          return value;
        }
      }
      await delay(100);
    }
    throw new Error(
      `Browser vector test timed out${cdp.exceptionText()}\nstderr:\n${cdp.stderr.slice(-2000)}`,
    );
  });
}

async function main() {
  const binary = findBrowser();
  const server = await startServer();
  const { port } = server.address();
  const url = `http://127.0.0.1:${port}/web/test/crypto-vectors.html`;
  try {
    const result = await runBrowser(binary, url);
    console.log(`Browser crypto vectors: ${result}`);
  } finally {
    server.close();
  }
}

main().catch((error) => {
  console.error(error && error.stack ? error.stack : String(error));
  process.exit(1);
});
