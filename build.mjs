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

const srcFile = path.join(__dirname, 'src', 'java', 'com', 'grandland', 'gdtaxrunner', 'GDTaxRunnerPlugin.java');

console.log('Compiling GDTaxRunnerPlugin.java...');
execFileSync('javac', [
  '--release', '17',
  '-encoding', 'UTF-8',
  '-cp', libs,
  '-d', buildDir,
  srcFile,
], { stdio: 'inherit' });

// Copy resources
for (const file of fs.readdirSync(path.join(__dirname, 'src', 'resources'))) {
  fs.copyFileSync(
    path.join(__dirname, 'src', 'resources', file),
    path.join(buildDir, file)
  );
}

const outJar = path.join(distDir, 'GDTaxRunner-1.0.0.jar');
console.log('Packaging', outJar);
execFileSync('jar', ['cf', outJar, '-C', buildDir, '.'], { stdio: 'inherit' });
console.log('Built:', outJar, `(${fs.statSync(outJar).size} bytes)`);
