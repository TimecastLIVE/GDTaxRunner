import fs from 'node:fs';
import path from 'node:path';
import { execFileSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const buildDir = path.join(__dirname, 'build', 'classes');
const distDir = path.join(__dirname, 'dist');
fs.rmSync(buildDir, { recursive: true, force: true });
fs.mkdirSync(buildDir, { recursive: true });
fs.mkdirSync(distDir, { recursive: true });

const libsDir = path.join(__dirname, 'libs');
const libs = fs.readdirSync(libsDir)
  .filter((f) => f.endsWith('.jar'))
  .map((f) => path.join(libsDir, f))
  .join(path.delimiter);

const srcDir = path.join(__dirname, 'src', 'java', 'com', 'grandland', 'gdtaxrunner');
const srcFiles = fs.readdirSync(srcDir)
  .filter((f) => f.endsWith('.java'))
  .map((f) => path.join(srcDir, f));

console.log('Compiling', srcFiles.map((f) => path.basename(f)).join(', '), '...');
execFileSync('javac', [
  '--release', '17',
  '-encoding', 'UTF-8',
  '-cp', libs,
  '-d', buildDir,
  ...srcFiles,
], { stdio: 'inherit' });

// Copy resources
for (const file of fs.readdirSync(path.join(__dirname, 'src', 'resources'))) {
  fs.copyFileSync(
    path.join(__dirname, 'src', 'resources', file),
    path.join(buildDir, file)
  );
}

const pluginYml = fs.readFileSync(path.join(__dirname, 'src', 'resources', 'plugin.yml'), 'utf8');
const versionMatch = pluginYml.match(/^version:\s*['"]?([^'"\r\n]+)['"]?/m);
const version = versionMatch ? versionMatch[1].trim() : '1.0.0';

const outJar = path.join(distDir, `GDTaxRunner-${version}.jar`);
console.log('Packaging', outJar);
execFileSync('jar', ['cf', outJar, '-C', buildDir, '.'], { stdio: 'inherit' });
console.log('Built:', outJar, `(${fs.statSync(outJar).size} bytes)`);
