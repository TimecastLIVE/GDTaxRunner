import fs from 'node:fs';
import path from 'node:path';
import https from 'node:https';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const libsDir = path.join(__dirname, 'libs');
fs.mkdirSync(libsDir, { recursive: true });

function get(url) {
  return new Promise((resolve, reject) => {
    https.get(url, { headers: { 'User-Agent': 'GDTaxRunner-Build/1.0' } }, (res) => {
      if (res.statusCode >= 300 && res.statusCode < 400 && res.headers.location) {
        return resolve(get(res.headers.location));
      }
      const chunks = [];
      res.on('data', (c) => chunks.push(c));
      res.on('end', () => resolve({ status: res.statusCode, body: Buffer.concat(chunks) }));
    }).on('error', reject);
  });
}

async function download(url, dest) {
  console.log('Downloading', url);
  const res = await get(url);
  if (res.status !== 200) throw new Error(`HTTP ${res.status} for ${url}`);
  fs.writeFileSync(dest, res.body);
  console.log('Saved', dest, `(${res.body.length} bytes)`);
}

async function resolveLatestSnapshotJar(baseUrl, artifact) {
  const meta = await get(`${baseUrl}/maven-metadata.xml`);
  if (meta.status !== 200) throw new Error(`HTTP ${meta.status} for ${baseUrl}/maven-metadata.xml`);
  const xml = meta.body.toString('utf8');
  const versions = [...xml.matchAll(/<version>([^<]+)<\/version>/g)].map((m) => m[1]);
  const latest = versions[versions.length - 1];
  console.log(`Latest ${artifact} version:`, latest);
  if (!latest.endsWith('-SNAPSHOT')) {
    return `${baseUrl}/${latest}/${artifact}-${latest}.jar`;
  }
  const snapMeta = await get(`${baseUrl}/${latest}/maven-metadata.xml`);
  const sxml = snapMeta.body.toString('utf8');
  const sv = sxml.match(/<extension>jar<\/extension>[\s\S]*?<value>([^<]+)<\/value>/)
    || sxml.match(/<value>([^<]+)<\/value>/);
  const val = sv ? sv[1] : latest;
  return `${baseUrl}/${latest}/${artifact}-${val}.jar`;
}

async function main() {
  // 1. VaultAPI
  await download(
    'https://jitpack.io/com/github/MilkBowl/VaultAPI/1.7.1/VaultAPI-1.7.1.jar',
    path.join(libsDir, 'VaultAPI.jar')
  );

  // 2. GriefDefender API
  const gdJarUrl = await resolveLatestSnapshotJar(
    'https://repo.glaremasters.me/repository/bloodshot/com/griefdefender/api',
    'api'
  );
  await download(gdJarUrl, path.join(libsDir, 'griefdefender-api.jar'));

  // 3. Paper API 1.20.4 (Java 17 bytecode, binary-compatible across Paper 1.20.4 -> 1.21 -> 26.2 -> 26.4+)
  const snapMeta = await get('https://repo.papermc.io/repository/maven-public/io/papermc/paper/paper-api/1.20.4-R0.1-SNAPSHOT/maven-metadata.xml');
  const sxml = snapMeta.body.toString('utf8');
  const sv = sxml.match(/<extension>jar<\/extension>[\s\S]*?<value>([^<]+)<\/value>/)
    || sxml.match(/<value>([^<]+)<\/value>/);
  const val = sv ? sv[1] : '1.20.4-R0.1-SNAPSHOT';
  await download(
    `https://repo.papermc.io/repository/maven-public/io/papermc/paper/paper-api/1.20.4-R0.1-SNAPSHOT/paper-api-${val}.jar`,
    path.join(libsDir, 'paper-api.jar')
  );

  // 4. Transitive compile-time APIs bundled by Paper at runtime
  await download(
    'https://repo1.maven.org/maven2/net/kyori/adventure-api/4.17.0/adventure-api-4.17.0.jar',
    path.join(libsDir, 'adventure-api.jar')
  );
  await download(
    'https://repo1.maven.org/maven2/net/md-5/bungeecord-chat/1.20-R0.2/bungeecord-chat-1.20-R0.2.jar',
    path.join(libsDir, 'bungeecord-chat.jar')
  );

  // Also grab Guava / Adventure / etc. only if javac needs them — Paper API depends on adventure-api / gson / snakeyaml? Let's check!
}

main().catch((e) => {
  console.error(e);
  process.exit(1);
});
