/* global process */
import { URL } from 'node:url';
// Refuse to put simulated assignments in the configured deployment.
import assert from 'node:assert/strict';
import { X509Certificate, createHash } from 'node:crypto';
import fs from 'node:fs/promises';
import https from 'node:https';
import { chromium } from '@playwright/test';

export async function consoleTest() {
  const base = process.env.GLASS_TEST_ORIGIN;
  assert.match(base, /^https:\/\/127\.0\.0\.1:[0-9]{4,5}$/);
  assert.notEqual(new URL(base).port, '8443');
  assert.equal(process.env.GLASS_TEST_DISPOSABLE, 'yes');
  const ca = await fs.readFile(process.env.GLASS_TEST_CA);
  const admin = (await fs.readFile(process.env.GLASS_TEST_ADMIN_FILE, 'utf8')).trim();
  const folder = process.env.GLASS_TEST_IMAGES;
  await fs.mkdir(folder, { recursive: true });
  const fingerprint = await new Promise((resolve, reject) => {
    https.get(base + '/healthz', { ca }, response => {
      const key = new X509Certificate(response.socket.getPeerCertificate().raw).publicKey;
      response.resume();
      resolve(createHash('sha256').update(key.export({ format: 'der', type: 'spki' })).digest('base64'));
    }).on('error', reject);
  });
  const browser = await chromium.launch({ args: ['--ignore-certificate-errors-spki-list=' + fingerprint] });
  return { base, admin, folder, browser };
}
