module.exports = {
  dependency: {
    platforms: {
      android: {
        sourceDir: 'android',
        packageImportPath: 'import app.winix.reactnative.WinixReactPackage;',
        packageInstance: 'new WinixReactPackage()',
      },
      ios: { podspecPath: 'WinixSDK.podspec' },
    },
  },
};
