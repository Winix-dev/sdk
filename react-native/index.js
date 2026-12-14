const { NativeModules, Linking } = require('react-native');
const { createWinix } = require('./bridge');

module.exports = createWinix(() => NativeModules.WinixModule, Linking);
