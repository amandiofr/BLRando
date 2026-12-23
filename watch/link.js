/*
 * Link with the phone. Messages from the phone (JSON):
 *   { t:"frame", img:"<jpeg base64>", rec:true|false,
 *     dist:"12.4 km", dur:"3 h 25", off:62 | null,
 *     northUp: true, heading: walking direction in degrees from north (GPS) | null }
 *     car, flag: [x, y] pixels of the track ends from the image center | null (frames only)
 *     sun: {az, alt}, moon: {az, alt, phase} in degrees, phase 0..1 (0.5 = full) | absent
 *   The map is north up and centered on the hiker; the watch turns it with its compass
 *   and draws the arrow.
 *   { t:"vibrate", pattern:[...] }
 * Messages to the phone:
 *   { t:"zoom", delta:+1|-1 }   { t:"hello" }
 *   Each one carries this page's id and a number (n): sent again when it gets no answer, done once by the phone.
 *
 * On the watch: Samsung Accessory (SAP) — to be written once the certificate works.
 * In the browser preview: a fake phone that sends a sample map.
 */
var Link = (function () {
    'use strict';
    var handlers = [];
    // This page's id: several watches can share the phone, each one is told apart by it
    // (?as=<id> in the preview: speak as a given watch page, for screenshots)
    var ID = (/[?&]as=([a-z0-9]{1,16})/.exec(location.search) || [])[1] || Math.random().toString(36).slice(2, 10);
    var onTizen = typeof tizen !== 'undefined' && typeof webapis !== 'undefined' && webapis.sa;

    function emit(msg) { handlers.forEach(function (h) { h(msg); }); }

    // Watch battery in percent, -1 when the browser doesn't tell (Battery Status API)
    var battery = -1;
    try {
        // (Not when speaking as another watch, ?as=: the PC's battery would replace the watch's)
        if (navigator.getBattery && !/[?&]as=/.test(location.search)) navigator.getBattery().then(function (b) {
            // The watch browser first reports a placeholder (100 %, charging) until it has read the battery,
            // then the real level: the placeholder is treated as unknown.
            function update() {
                var fake = b.level === 1 && (b.charging || b.dischargingTime === Infinity);
                battery = fake ? -1 : Math.round(b.level * 100);
            }
            update();
            b.addEventListener('levelchange', update);
            setInterval(update, 30000); // in case the level changes without an event
        });
    } catch (e) { /* not available */ }

    function fakePhone() {
        var zoom = 15, t0 = Date.now(), dist = 0;
        function frame() {
            var min = Math.floor((Date.now() - t0) / 60000) + 205;  // 3 h 25 and counting
            dist += 0.01;
            // A real frame captured from the phone, when the preview provides one
            var real = window.parent && window.parent.SAMPLE_FRAME;
            if (real) {
                var f = JSON.parse(JSON.stringify(real));
                f.off = (Math.floor((Date.now() - t0) / 10000) % 2 === 1) ? 62 : null;
                emit(f);
                return;
            }
            emit({
                t: 'frame', img: null, src: '../watch-preview/sample-map.jpg',
                rec: true,
                dist: (12.4 + dist).toFixed(1) + ' km',
                dur: Math.floor(min / 60) + ' h ' + ('0' + min % 60).slice(-2),
                off: (Math.floor((Date.now() - t0) / 10000) % 2 === 1) ? 62 : null,  // alert every other 10 s
                zoom: zoom,
                heading: 35  // walking north-east on the sample map
            });
        }
        setTimeout(frame, 800);
        setInterval(frame, 5000);
        return {
            send: function (msg, done) {
                if (msg.t === 'zoom') { zoom = Math.max(10, Math.min(18, zoom + msg.delta)); frame(); }
                if (done) done(true);
            }
        };
    }

    /* Preview served by watch-preview/bridge.py: live frames from the real phone over adb */
    function bridge() {
        var last = {}; // last answer for each path, without its parameters
        function poll(path) {
            var x = new XMLHttpRequest();
            x.open('GET', path + q(), true);
            // A request stuck by a Wi-Fi hiccup is dropped, so it doesn't hold up the next ones
            x.timeout = 8000;
            x.onload = function () {
                if (x.status === 200 && x.responseText.length > 2 && x.responseText !== last[path]) {
                    last[path] = x.responseText;
                    try { emit(JSON.parse(x.responseText)); } catch (e) { /* partial file */ }
                }
            };
            x.send();
        }
        // Travel with each poll: our screen state (the phone only draws maps for a screen that is on), and our
        // battery level, so the phone can show every watch's battery in the menus
        function q() { return '?id=' + ID + '&on=' + (document.hidden ? 0 : 1) + (battery >= 0 ? '&batt=' + battery : ''); }
        setInterval(function () { poll('/frame'); poll('/beat'); }, 1000);
        poll('/frame');

        // Messages to the phone, one at a time and in order. The Wi-Fi may drop one (the watch just woke up...):
        // sent again until the phone answers, then given up after GIVE_UP_MS, and 'done' tells which.
        var GIVE_UP_MS = 15000, RETRY_MS = 700;
        var queue = [], sending = false;
        var number = Date.now(); // goes on from the clock: a reloaded page with the same id (?as=) never uses one twice

        function next() {
            if (!queue.length) { sending = false; return; }
            sending = true;
            var m = queue[0], x = new XMLHttpRequest(), over = false;
            function end(ok) {
                if (over) return;
                over = true;
                if (!ok && Date.now() - m.at < GIVE_UP_MS) { setTimeout(next, RETRY_MS); return; }
                queue.shift();
                if (m.done) try { m.done(ok); } catch (e) { /* the next messages still go */ }
                next();
            }
            x.open('GET', '/msg?b=' + encodeURIComponent(btoa(unescape(encodeURIComponent(m.text)))), true);
            x.timeout = 4000;
            x.onload = function () { end(x.status === 204); };
            x.onerror = x.ontimeout = x.onabort = function () { end(false); };
            x.send();
        }

        return {
            // Any watch message goes to the phone (base64 JSON -> WatchServer -> WatchLink)
            send: function (msg, done) {
                msg.n = ++number;
                queue.push({ text: JSON.stringify(msg), done: done, at: Date.now() });
                if (!sending) next();
            }
        };
    }

    var transport = onTizen ? null /* SAP, later */
        : (location.protocol.indexOf('http') === 0 ? bridge() : fakePhone());

    return {
        id: ID,
        /** Battery of this watch in percent, -1 if unknown. */
        battery: function () { return battery; },
        onMessage: function (h) { handlers.push(h); },
        /** Sends [msg]; done(true) once the phone has it, done(false) when it could not be reached. */
        send: function (msg, done) { msg.id = ID; if (transport) transport.send(msg, done); }
    };
})();
