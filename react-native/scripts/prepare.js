const fs = require('node:fs');
const path = require('node:path');

const root = path.resolve(__dirname, '..');
const repository = path.resolve(root, '..');
for (const [source, target] of [
  ['android/sdk/src/main', 'native/android'],
  ['ios/Sources/WinixSDK', 'native/ios/WinixSDK'],
]) {
  const original = path.join(repository, source);
  if (fs.existsSync(original)) {
    fs.rmSync(path.join(root, target), { recursive: true, force: true });
    fs.cpSync(original, path.join(root, target), { recursive: true });
  }
}
const manifest = path.join(root, 'native/android/AndroidManifest.xml');
if (fs.existsSync(manifest)) {
  fs.mkdirSync(path.join(root, 'android/src/main'), { recursive: true });
  fs.copyFileSync(manifest, path.join(root, 'android/src/main/AndroidManifest.xml'));
}
if (!fs.existsSync(manifest)) {
  throw new Error('Native SDK sources missing; run prepare from the SDK repository before packing.');
}
fs.copyFileSync(path.join(repository, 'android/sdk/consumer-rules.pro'), path.join(root, 'android/consumer-rules.pro'));
fs.copyFileSync(path.join(repository, 'LICENSE'), path.join(root, 'LICENSE'));
