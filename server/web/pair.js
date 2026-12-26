// The code sits behind the # so it never reaches a server log.
const code = location.hash.slice(1);
if (/^[A-Z0-9-]{8,9}$/i.test(code)) {
  document.getElementById("go").href = "notified://pair?server=" + encodeURIComponent(location.origin) + "&code=" + encodeURIComponent(code);
  document.getElementById("none").hidden = true;
  document.getElementById("has").hidden = false;
}
