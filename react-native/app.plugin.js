const { withAndroidManifest, withInfoPlist, withGradleProperties, createRunOncePlugin } = require('@expo/config-plugins');
const helpers = require('./plugin-helpers');

function withWinix(config, options = {}) {
  helpers.validate(options);
  config = withAndroidManifest(config, mod => {
    mod.modResults.manifest = helpers.androidManifest(mod.modResults.manifest, options, mod.android.package);
    return mod;
  });
  config = withInfoPlist(config, mod => {
    mod.modResults = helpers.infoPlist(mod.modResults, options, mod.ios.bundleIdentifier);
    return mod;
  });
  return withGradleProperties(config, mod => {
    for (const [key, value] of [['android.minSdkVersion', '26'], ['android.compileSdkVersion', '36']]) {
      const existing = mod.modResults.find(entry => entry.type === 'property' && entry.key === key);
      if (existing) existing.value = String(Math.max(Number(existing.value) || 0, Number(value)));
      else mod.modResults.push({ type: 'property', key, value });
    }
    return mod;
  });
}

module.exports = createRunOncePlugin(withWinix, '@winix/sdk', require('./package.json').version);
