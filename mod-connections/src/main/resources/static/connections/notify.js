// Zeigt einen Hinweis, wenn über /ws connections.request oder connections.match ankommt.
(function () {
    "use strict";
    var box = document.getElementById("connections-notice");
    if (!box || !window.WebSocket) {
        return;
    }
    var retry = 1000;
    function connect() {
        var proto = location.protocol === "https:" ? "wss:" : "ws:";
        var ws = new WebSocket(proto + "//" + location.host + "/ws");
        ws.onopen = function () { retry = 1000; };
        ws.onmessage = function (ev) {
            var msg;
            try { msg = JSON.parse(ev.data); } catch (e) { return; }
            var key = msg && msg.type === "connections.request" ? "textRequest"
                : msg && msg.type === "connections.match" ? "textMatch" : null;
            if (key) {
                box.textContent = box.dataset[key] || "";
                box.hidden = false;
            }
        };
        ws.onclose = function () {
            setTimeout(connect, retry);
            retry = Math.min(retry * 2, 30000);
        };
    }
    connect();
}());
