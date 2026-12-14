const WINIX_LINK = /^wnx-[a-z0-9][a-z0-9.-]*:\/\/m(?:[/?#]|$)/i;

function isWinixLink(value) {
  return typeof value === 'string' && value.length <= 2048 && WINIX_LINK.test(value.trim());
}

function redirectSystemPath({ path } = {}, fallback = '/') {
  return isWinixLink(path) ? fallback : path;
}

module.exports = { isWinixLink, redirectSystemPath };
