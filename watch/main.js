/*
 * BLRando watch.
 * Shows the north-up map sent by the phone, turned with the watch compass; time, duration, distance.
 * Alarms (vibration + message): off track, link with the phone lost, GPS lost on the phone, low battery.
 * Tap on the map (back key in the Tizen app): menu to start / stop the recording, center or fit the map.
 */
(function () {
    'use strict';

    var $ = function (id) { return document.getElementById(id); };
    function pad(n) { return (n < 10 ? '0' : '') + n; }
    function vibrate(pattern) { try { navigator.vibrate(pattern); } catch (e) { /* not supported */ } }

    var ALARM = [500, 200, 500, 200, 500];   // something is wrong
    var OK_PULSE = 200;                      // back to normal
    var LOST_MS = 30000;                     // no message from the phone for this long = link lost
    var REMIND_MS = 120000;                  // repeat the link alarm every 2 min

    var state = { rec: false, hasRef: false, guiding: false };
    var lastMsg = Date.now();
    var linkLost = false, linkRemindAt = 0;
    var wasOff = false, wasGpsLost = false;
    var phoneBattAlerted = 100, watchBattAlerted = 100;
    var zoomTimer = null, alertTimer = null;

    // ------------------------------------------------------------------ alerts banner

    /** Short message in the middle of the screen; sticky ones stay until cleared. */
    function showAlert(text, sticky) {
        $('status').textContent = text;
        $('status').style.display = 'block';
        clearTimeout(alertTimer);
        if (!sticky) alertTimer = setTimeout(function () { refreshSticky(); }, 5000);
    }

    /** Sticky alerts, most important first. */
    function refreshSticky() {
        if (linkLost) showAlert(I18n.t('linkLost'), true);
        else if (wasGpsLost) showAlert(I18n.t('gpsLost'), true);
        else $('status').style.display = 'none';
    }

    $('status').textContent = I18n.t('connecting');

    // ------------------------------------------------------------------ clock and link watchdog

    var lastTick = Date.now();

    function tick() {
        var d = new Date();
        $('time').textContent = pad(d.getHours()) + ':' + pad(d.getMinutes());
        var now = Date.now();
        // Page frozen while the screen was off (the tick runs every second otherwise): the watch
        // is waking up and its Wi-Fi needs time to come back, so the silence doesn't count.
        if (now - lastTick > 5000) lastMsg = Math.max(lastMsg, now);
        lastTick = now;
        if (!linkLost && now - lastMsg > LOST_MS) {
            linkLost = true;
            linkRemindAt = now + REMIND_MS;
            vibrate(ALARM);
            refreshSticky();
        } else if (linkLost && now > linkRemindAt) {
            linkRemindAt = now + REMIND_MS;
            vibrate(ALARM);
        }
    }

    // ------------------------------------------------------------------ compass: map aligned with the ground

    var gpsHeading = null;   // walking direction, degrees from north
    var compass = 0;         // where the top of the watch points, degrees from north (smoothed, unwrapped)
    var compassSeen = false;

    /**
     * In the watch web browser there is no compass event: the map then turns with the walking
     * direction (GPS heading), so the arrow points up and the N marker shows where north is.
     */
    var inBrowser = typeof tizen === 'undefined' && location.protocol.indexOf('http') === 0
        && location.pathname.indexOf('watch-preview') < 0 && window.parent === window
        || location.search.indexOf('browser') >= 0; // preview.html?watch: same behaviour on a PC

    var fitView = false; // view moved or "englober": north up, the position is drawn on the image by the phone

    // ------------------------------------------------------------------ pan: drag the map with a finger
    // panX/panY: offset of the shown image under the finger (screen px). When the finger lifts, the move is
    // sent to the phone; it waits in 'pending' until a frame says the phone drew it (frame.pans[our id] >= its
    // seq): it is then taken out of panX/panY, since the new image includes it.
    // (Sending the move while the finger moves, with faster image requests, was tried: not better.)
    var panX = 0, panY = 0, dragging = false, panSent = 0;
    var pending = []; // {seq, x, y}: steps sent, not yet in an image
    var dragAdjust = null; // set by the touch code: shifts the finger origin when an image takes a step in

    function sendPanStep() {
        var px = 0, py = 0;
        pending.forEach(function (p) { px += p.x; py += p.y; });
        var mx = panX - px, my = panY - py; // finger move not sent yet
        if (Math.abs(mx) + Math.abs(my) < 3) return;
        // The phone works on the north-up image: turn the finger move back by the map rotation
        var c = (fitView ? 0 : compass % 360) * Math.PI / 180;
        var ix = mx * Math.cos(c) - my * Math.sin(c);
        var iy = mx * Math.sin(c) + my * Math.cos(c);
        var seq = ++panSent;
        pending.push({ seq: seq, x: mx, y: my });
        Link.send({ t: 'pan', dx: Math.round(ix), dy: Math.round(iy), seq: seq }, function (ok) {
            // The phone never got it: no image will include it, the map goes back
            if (!ok) { takeOut(function (p) { return p.seq === seq; }); applyRotation(); }
        });
    }

    /** The steps chosen by 'gone' leave the finger offset. */
    function takeOut(gone) {
        var sx = 0, sy = 0;
        pending = pending.filter(function (p) {
            if (!gone(p)) return true;
            sx += p.x; sy += p.y; return false;
        });
        if (!sx && !sy) return;
        panX -= sx; panY -= sy;
        if (dragAdjust) dragAdjust(sx, sy);
    }

    /** A frame arrived: it includes the steps up to 'ack'. */
    function panAcked(ack) { takeOut(function (p) { return p.seq <= ack; }); }

    var centering = false; // "center" sent: the next image that follows the hiker is shown without any offset
    function endCentering() {
        centering = false;
        takeOut(function () { return true; });
        if (!dragging) { panX = 0; panY = 0; }
    }

    (function () {
        var x0 = 0, y0 = 0, touching = false;
        dragAdjust = function (sx, sy) { x0 += sx; y0 += sy; };
        document.addEventListener('touchstart', function (ev) {
            // A second finger lands (pinch): the drag ends here, what it moved is sent
            if (menuItems || ev.touches.length !== 1) { endDrag(); return; }
            touching = true; dragging = false;
            x0 = ev.touches[0].clientX - panX; y0 = ev.touches[0].clientY - panY;
        }, { passive: true });
        document.addEventListener('touchmove', function (ev) {
            if (!touching) return;
            var dx = ev.touches[0].clientX - x0, dy = ev.touches[0].clientY - y0;
            if (!dragging && Math.abs(dx - panX) + Math.abs(dy - panY) < 10) return; // still a tap
            dragging = true;
            ev.preventDefault(); // no page scroll (that would count as the bezel)
            panX = dx; panY = dy;
            applyRotation();
        }, { passive: false });
        function endDrag() {
            if (!touching) return;
            touching = false;
            if (!dragging) return;
            dragging = false;
            sendPanStep();
            justDragged = Date.now();
        }
        document.addEventListener('touchend', endDrag);
        document.addEventListener('touchcancel', endDrag);
    })();
    var justDragged = 0; // the click that may follow a drag must not open the menu

    // ------------------------------------------------------------------ pinch: zoom the map, not the page
    // Two fingers: the browser would zoom the whole page. Each third of a zoom level (like one bezel
    // click) is sent to the phone while the fingers move.
    (function () {
        var d0 = 0, sent = 0;
        function gap(ev) {
            var a = ev.touches[0], b = ev.touches[1];
            return Math.sqrt(Math.pow(a.clientX - b.clientX, 2) + Math.pow(a.clientY - b.clientY, 2));
        }
        document.addEventListener('touchstart', function (ev) {
            if (ev.touches.length === 2 && !menuItems) { d0 = gap(ev); sent = 0; }
        }, { passive: true });
        document.addEventListener('touchmove', function (ev) {
            if (ev.touches.length < 2) return;
            ev.preventDefault(); // never let the browser zoom the page
            if (!d0 || menuItems) return;
            var steps = Math.round(Math.log(gap(ev) / d0) / Math.LN2 * 3);
            while (sent < steps) { sent++; Link.send({ t: 'zoom', delta: 1 }); showZoomTip(1); }
            while (sent > steps) { sent--; Link.send({ t: 'zoom', delta: -1 }); showZoomTip(-1); }
        }, { passive: false });
        document.addEventListener('touchend', function (ev) {
            if (d0 && ev.touches.length < 2) { d0 = 0; justDragged = Date.now(); }
        });
    })();

    function applyRotation() {
        if (inBrowser && !compassSeen && gpsHeading !== null) compass = gpsHeading;
        var c = fitView ? 0 : compass % 360;
        // panX/panY: finger offset, until the phone sends the moved map
        var t = 'translate(' + panX + 'px,' + panY + 'px) rotate(' + (-c) + 'deg)';
        $('map').style.transform = t;
        $('map2').style.transform = t;
        $('northRing').style.transform = 'rotate(' + (-c) + 'deg)';
        // North near the top: hide the "N" (the triangle stays) so it doesn't cover the time
        var fromTop = Math.abs(((c % 360) + 540) % 360 - 180); // degrees between north and the top, 0..180
        $('northLetter').style.display = fromTop < 30 ? 'none' : '';
        placeSky('sun', c);
        placeSky('moon', c);
        placeEnd('car', c);
        placeEnd('flag', c);
        placePhotos(c);
        $('hikerDot').style.display = 'none';
        if (fitView) {
            $('hiker').style.display = 'none';
        } else {
            // Direction unknown (standing still since the start): the arrow points north
            $('hiker').style.display = 'block';
            $('hiker').style.transform = 'rotate(' + ((gpsHeading === null ? 0 : gpsHeading) - c) + 'deg)';
        }
    }

    // ------------------------------------------------------------------ sun, moon, track ends

    var sky = { sun: null, moon: null };   // {az, alt[, phase]} from the phone, degrees
    var ends = { car: null, flag: null };  // [x, y] pixels from the image center, north up

    /** Sun or moon mark on the rim, at its azimuth; upright icon; dimmed below the horizon. */
    function placeSky(name, c) {
        var b = sky[name], ring = $(name + 'Ring');
        if (!b) { ring.style.display = 'none'; return; }
        ring.style.display = 'block';
        ring.className = 'skyRing' + (b.alt < 0 ? ' below' : '');
        var a = b.az - c;
        ring.style.transform = 'rotate(' + a + 'deg)';
        $(name + 'Mark').style.transform = 'rotate(' + (-a) + 'deg)';
        if (name === 'moon') $('moonLit').setAttribute('d', moonPath(b.phase, 10));
        if (name === 'sun') placeSunset(b, a);
    }

    /**
     * Sunset time curved along the rim, beside the sun mark at screen angle a (degrees clockwise from the top),
     * at the same distance from the edge: towards the bottom when the sun is in the upper half, towards the top
     * when it is in the lower half. The arc runs clockwise when the text is in the upper half and counter-clockwise
     * when it is in the lower half, so the text is never upside down.
     */
    function placeSunset(b, a) {
        var el = $('sunsetText');
        if (!b.set) { el.style.display = 'none'; return; }
        var sun = ((a % 360) + 360) % 360;
        var lower = Math.cos(sun * Math.PI / 180) < 0;
        var right = sun < 180;
        // Text center 47 px along the rim from the sun center (half sun + gap + half text), sun centered at r = 159
        var step = 47 / 159 * 180 / Math.PI;
        var ang = sun + (lower === right ? -step : step);
        // Orientation from where the text itself is: in the lower half the letters stand on the rim side
        // (top towards the center), in the upper half on the center side (top towards the rim).
        lower = Math.cos(ang * Math.PI / 180) < 0;
        // Baseline: digits (about 16 px high) centered on r = 159
        var r = lower ? 167 : 151, span = 40;
        function pt(deg) {
            var t = deg * Math.PI / 180;
            return (180 + r * Math.sin(t)).toFixed(1) + ',' + (180 - r * Math.cos(t)).toFixed(1);
        }
        $('sunsetPath').setAttribute('d', lower
            ? 'M' + pt(ang + span) + ' A' + r + ',' + r + ' 0 0 0 ' + pt(ang - span)
            : 'M' + pt(ang - span) + ' A' + r + ',' + r + ' 0 0 1 ' + pt(ang + span));
        $('sunsetLabel').textContent = b.set;
        el.setAttribute('class', 'skyText' + (b.alt < 0 ? ' below' : ''));
        el.style.display = 'block';
    }

    /**
     * Lit part of the moon disc of radius r, as seen from the northern hemisphere:
     * lit on the right while waxing (phase < 0.5), on the left while waning.
     * Outer limb = half circle; terminator = half ellipse of width r·|cos(2π·phase)|.
     */
    function moonPath(phase, r) {
        var k = Math.cos(2 * Math.PI * phase);
        var rx = Math.abs(k) * r;
        var waxing = phase < 0.5, crescent = k > 0;
        if (phase < 0.02 || phase > 0.98) return ''; // new moon: dark disc only
        var limb = waxing ? 1 : 0;
        var term = waxing ? (crescent ? 0 : 1) : (crescent ? 1 : 0);
        return 'M0,' + (-r) + ' A' + r + ',' + r + ' 0 0 ' + limb + ' 0,' + r +
               ' A' + rx.toFixed(2) + ',' + r + ' 0 0 ' + term + ' 0,' + (-r) + ' Z';
    }

    /** Camera pins of the GPX photo stops: as many copies of #photoMark as needed, placed like the ends. */
    var photoEls = [];
    function placePhotos(c) {
        var pts = ends.photos || [];
        while (photoEls.length < pts.length) {
            var el = $('photoMark').cloneNode(true);
            el.removeAttribute('id');
            $('photoMark').parentNode.insertBefore(el, $('photoMark'));
            photoEls.push(el);
        }
        var a = -c * Math.PI / 180;
        photoEls.forEach(function (el, i) {
            var p = pts[i];
            if (!p) { el.style.display = 'none'; return; }
            var x = p[0] * Math.cos(a) - p[1] * Math.sin(a) + panX + window.innerWidth / 2;
            var y = p[0] * Math.sin(a) + p[1] * Math.cos(a) + panY + window.innerHeight / 2;
            el.style.left = Math.round(x - 11) + 'px';
            el.style.top = Math.round(y - 29) + 'px';
            el.style.display = 'block';
        });
    }

    /** Car or flag pin: its tip on the point, turned with the map, the icon itself upright. */
    function placeEnd(name, c) {
        var p = ends[name], el = $(name + 'Mark');
        if (!p) { el.style.display = 'none'; return; }
        var a = -c * Math.PI / 180;
        var x = p[0] * Math.cos(a) - p[1] * Math.sin(a) + panX + window.innerWidth / 2;
        var y = p[0] * Math.sin(a) + p[1] * Math.cos(a) + panY + window.innerHeight / 2;
        el.style.left = Math.round(x - 13) + 'px';
        el.style.top = Math.round(y - 34) + 'px';
        el.style.display = 'block';
    }

    function onOrientation(ev) {
        if (ev.alpha === null || ev.alpha === undefined) return;
        // alpha turns counter-clockwise; compass heading turns clockwise
        var target = (360 - ev.alpha) % 360;
        if (!compassSeen) { compass = target; compassSeen = true; }
        // Shortest way round, then a light low-pass so the map doesn't shake
        var cur = ((compass % 360) + 360) % 360;
        var diff = ((target - cur + 540) % 360) - 180;
        compass += diff * 0.35;
        applyRotation();
    }
    window.addEventListener('deviceorientationabsolute', onOrientation);
    window.addEventListener('deviceorientation', onOrientation);
    // No compass on this watch: the map simply stays north up (compass = 0)

    // ------------------------------------------------------------------ messages from the phone

    /** Bezel click: "zoom +" or "zoom −" at once (the new map arrives a moment later). */
    function showZoomTip(delta) {
        $('zoomTip').textContent = delta > 0 ? 'zoom +' : 'zoom −';
        $('zoomTip').style.display = 'block';
        clearTimeout(zoomTimer);
        zoomTimer = setTimeout(function () { $('zoomTip').style.display = 'none'; zoomTimer = null; }, 1500);
    }

    /** Fields common to frames and heartbeats. */
    var firstMsg = true, pageVer = null;

    function onStatus(m) {
        lastMsg = Date.now();
        // BLRando was reinstalled on the phone: reload to get the new page (only in the browser)
        if (m.ver !== undefined) {
            if (pageVer === null) pageVer = m.ver;
            else if (m.ver !== pageVer && inBrowser) { location.reload(); return; }
        }
        // Phone language (it may change in the phone settings): redraw the texts on screen
        if (m.lang && I18n.set(m.lang)) {
            refreshSticky();
            if (menuItems) drawMenu();
        }
        if (linkLost) { linkLost = false; vibrate(OK_PULSE); refreshSticky(); }
        if (firstMsg) { firstMsg = false; refreshSticky(); } // hides "Connexion au téléphone…"

        state.rec = !!m.rec;
        state.hasRef = !!m.hasRef; state.guiding = !!m.guiding;
        if (m.phoneBatt !== undefined) state.phoneBatt = m.phoneBatt;
        if (m.watches !== undefined) state.watches = m.watches;
        if (menuItems && !armed) drawMenu(); // recording started/stopped from the phone
        if (m.heading !== undefined) gpsHeading = m.heading;
        if (m.fit !== undefined) fitView = !!m.fit; // only in frames
        if (m.sun !== undefined) sky.sun = m.sun;
        if (m.moon !== undefined) sky.moon = m.moon;
        applyRotation();

        $('rec').style.display = m.rec ? 'inline-block' : 'none';
        if (m.rec) {
            $('bottom').textContent = m.dur + ' · ' + m.dist;
            $('bottom').style.display = 'block';
        } else {
            $('bottom').style.display = 'none';
        }

        // Off track (lifebuoy)
        var off = m.off !== null && m.off !== undefined;
        $('offRing').style.display = off ? 'block' : 'none';
        $('offText').style.display = off ? 'block' : 'none';
        if (off) $('offText').textContent = '⚠ ' + m.off + ' m';
        if (off && !wasOff) vibrate([700, 300, 700, 300, 700]);
        if (!off && wasOff) vibrate(OK_PULSE);
        wasOff = off;

        // GPS lost on the phone
        var gpsLost = !!m.gpsLost;
        if (gpsLost && !wasGpsLost) { wasGpsLost = true; vibrate(ALARM); refreshSticky(); }
        if (!gpsLost && wasGpsLost) { wasGpsLost = false; vibrate(OK_PULSE); refreshSticky(); }

        // Phone battery: alert once at 15 %, again at 5 %
        if (m.phoneBatt >= 0) checkBattery(m.phoneBatt, I18n.t('phone'), function (v) {
            if (v === undefined) return phoneBattAlerted; phoneBattAlerted = v; return v;
        });
    }

    function checkBattery(level, who, alerted) {
        var steps = [15, 5];
        for (var i = 0; i < steps.length; i++) {
            if (level <= steps[i] && alerted() > steps[i]) {
                alerted(steps[i]);
                vibrate([300, 150, 300]);
                showAlert('🔋 ' + who + ' ' + level + ' %', false);
                return;
            }
        }
        if (level > 20) alerted(100); // recharged: alerts again next time
    }

    function onFrame(m) {
        // Once the new image is decoded (not before, or the map would jump): the steps of our drag it already
        // includes leave the finger offset (pans = last step drawn for each watch; an older phone: all of them),
        // and the pins move to their places on it
        var ack = m.pans ? (m.pans[Link.id] || 0) : panSent;
        var car = m.car || null, flag = m.flag || null, photos = m.photos || [];
        // The frame's status too (view mode "fit", heading: they set how the image is turned): applied with
        // its image, otherwise the old image would show turned the new way for a moment
        function apply() {
            panAcked(ack);
            if (centering && m.fit === false) endCentering();
            ends.car = car; ends.flag = flag; ends.photos = photos;
            onStatus(m);
        }
        var src = m.img ? 'data:image/jpeg;base64,' + m.img : m.src;
        var front = shownMap();
        if (!src || src === front.getAttribute('src')) { apply(); return; }
        // The new image already includes our drag: if it showed before apply() took the drag out of the
        // finger offset, the map would flash moved twice. So it is decoded in the hidden image, then the
        // swap and apply() happen in the same script turn, painted together.
        var back = front.id === 'map' ? $('map2') : $('map');
        var seq = ++frameSeq;
        function swap() {
            if (seq !== frameSeq) return; // a newer frame is on its way
            back.onload = back.onerror = null;
            apply();
            back.classList.remove('hidden');
            front.classList.add('hidden');
        }
        if (back.getAttribute('src') === src) { swap(); return; } // already there: no new 'load' would come
        back.onload = back.onerror = function () {
            if (back.decode) back.decode().then(swap, swap); else swap();
        };
        back.src = src;
    }
    var frameSeq = 0;
    /** The map image on screen (the other one receives the next image). */
    function shownMap() { return $('map').classList.contains('hidden') ? $('map2') : $('map'); }

    Link.onMessage(function (m) {
        if (m.t === 'frame') onFrame(m);
        else if (m.t === 'beat') onStatus(m);
        else if (m.t === 'vibrate') vibrate(m.pattern);
    });

    // ------------------------------------------------------------------ watch battery

    try {
        tizen.systeminfo.addPropertyValueChangeListener('BATTERY', function (b) {
            checkBattery(Math.round(b.level * 100), I18n.t('watch'), function (v) {
                if (v === undefined) return watchBattAlerted; watchBattAlerted = v; return v;
            });
        });
    } catch (e) { /* preview */ }
    // In the web browser (no tizen API): the Battery Status API, read by link.js
    if (typeof tizen === 'undefined') setInterval(function () {
        var level = Link.battery();
        if (level >= 0) checkBattery(level, I18n.t('watch'), function (v) {
            if (v === undefined) return watchBattAlerted; watchBattAlerted = v; return v;
        });
    }, 60000);

    // ------------------------------------------------------------------ menu (tap on the map, or back key)
    // Graphic buttons like the phone app: left = back arrow (close the menu), right = record button,
    // stop button while recording; center / fit at the bottom. Start and stop need a second tap to confirm.

    var menuItems = null;  // non-null while the menu is open
    var armed = null;      // action waiting for its confirmation tap

    var ICONS = {
        back: '<svg viewBox="0 0 24 24"><path d="M20 12H5M11 5l-7 7 7 7" fill="none" stroke="#fff" stroke-width="2.6" stroke-linecap="round" stroke-linejoin="round"/></svg>',
        start: '<svg viewBox="0 0 24 24"><circle cx="12" cy="12" r="7.5" fill="#FF3B30"/></svg>',
        stop: '<svg viewBox="0 0 24 24"><rect x="6" y="6" width="12" height="12" rx="1.5" fill="#FF3B30"/></svg>',
        // Same icons as the phone app (ic_recenter, ic_fit)
        center: '<svg viewBox="0 0 24 24"><circle cx="12" cy="12" r="7" fill="none" stroke="#fff" stroke-width="2"/>' +
                '<path d="M12 1.5V6M12 18v4.5M1.5 12H6M18 12h4.5" stroke="#fff" stroke-width="2" stroke-linecap="round"/>' +
                '<circle cx="12" cy="12" r="2.2" fill="#fff"/></svg>',
        fit: '<svg viewBox="0 0 24 24"><path d="M3 9V3h6M15 3h6v6M21 15v6h-6M9 21H3v-6M3 3l6 6M21 3l-6 6M21 21l-6-6M3 21l6-6" ' +
             'fill="none" stroke="#fff" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"/></svg>'
    };

    var CONFIRM = {
        start: function () { return I18n.t('startQ'); },
        stop: function () { return I18n.t('stopQ'); }
    };

    /**
     * Samsung Tizen watches by model number (SM-Rxx.), oldest first: short name and release year.
     * The menu lists the watches oldest model first, so the order stays the same on every watch.
     */
    var MODELS = {
        '76': ['Gear S3', 2016], '77': ['Gear S3', 2016],
        '80': ['Galaxy Watch', 2018], '81': ['Galaxy Watch', 2018],
        '50': ['Watch Active', 2019],
        '82': ['Active 2', 2019], '83': ['Active 2', 2019],
        '84': ['Watch3', 2020], '85': ['Watch3', 2020]
    };

    function modelInfo(model) {
        var m = /SM-R(\d\d)/.exec(model || '');
        return (m && MODELS[m[1]]) || null;
    }

    /** Short name of a watch model (from the browser's User-Agent), e.g. SM-R830 -> "Active 2". */
    function watchName(model) {
        var info = modelInfo(model);
        return info ? info[0] : I18n.t('watch');
    }

    /** Oldest model first; unknown models last; same model: by model number, then by page id. */
    function byModelAge(a, b) {
        var ia = modelInfo(a.model), ib = modelInfo(b.model);
        var ya = ia ? ia[1] : 9999, yb = ib ? ib[1] : 9999;
        if (ya !== yb) return ya - yb;
        if (a.model !== b.model) return (a.model || '') < (b.model || '') ? -1 : 1;
        return a.id < b.id ? -1 : 1;
    }

    /** " 64 %" (red at 15 % or less), or nothing when the level is unknown (watch browsers don't tell). */
    function battText(level) {
        if (!(level >= 0)) return '';
        return ' <span' + (level <= 15 ? ' class="blow"' : '') + '>' + level + ' %</span>';
    }

    /**
     * Top of the menu: recording state, then the battery of the phone and of every connected watch
     * (this watch in yellow).
     */
    function menuTitle() {
        var lines = [];
        if (state.rec) lines.push(I18n.t('recording'));
        if (state.phoneBatt >= 0) lines.push(I18n.t('phone') + battText(state.phoneBatt));
        var watches = (state.watches || []).slice().sort(byModelAge);
        if (!watches.length) watches = [{ id: Link.id, model: '', batt: Link.battery() }];
        watches.forEach(function (w) {
            var mine = w.id === Link.id;
            var level = mine && Link.battery() >= 0 ? Link.battery() : w.batt;
            var line = watchName(w.model) + battText(level);
            lines.push(mine ? '<span class="bmine">' + line + '</span>' : line);
        });
        return lines.join('<br>');
    }

    function el(tag, cls, html) {
        var d = document.createElement(tag);
        d.className = cls;
        if (html) d.innerHTML = html;
        return d;
    }

    /** A tappable part of the menu: first tap arms the action, second tap on the same part runs it. */
    function actionPart(cls, act) {
        var b = el('div', cls + (armed === act ? ' armed' : ''), ICONS[act]);
        b.addEventListener('click', function (ev) {
            ev.stopPropagation(); // the tap must not reach the menu background (close) or the map
            if (armed === act) { runAction(act); return; }
            armed = act;
            vibrate(60);
            drawMenu();
        });
        return b;
    }

    /** View buttons (center, fit): no confirmation, they only change what the watch shows. */
    function viewButton(cls, act) {
        var b = el('div', 'mbtn msmall ' + cls, ICONS[act]);
        b.addEventListener('click', function (ev) {
            ev.stopPropagation();
            // "Fit": hide the center arrow at once. "Center": keep the moved view until the new image
            // arrives, otherwise its drawn arrow and the center arrow show together for a moment.
            if (act === 'fit') { fitView = true; applyRotation(); }
            runAction(act);
        });
        return b;
    }

    function drawMenu() {
        var box = $('menu');
        box.innerHTML = '';
        // Top line: the state, or the action waiting for confirmation
        var title = box.appendChild(el('div', 'mtitle' + (armed ? ' armed' : '')));
        if (armed) title.textContent = CONFIRM[armed]();
        else { title.className += ' batts'; title.innerHTML = menuTitle(); }

        var back = el('div', 'mbtn mleft', ICONS.back);
        back.addEventListener('click', function (ev) { ev.stopPropagation(); closeMenu(); });
        box.appendChild(back);

        // Record button: start, or stop while recording
        box.appendChild(actionPart('mbtn mright', state.rec ? 'stop' : 'start'));

        // Waiting for confirmation: big hint at the bottom (where the screen is wide) instead of the view buttons
        if (armed) {
            box.appendChild(el('div', 'mhint')).textContent = I18n.t('tapAgain');
            return;
        }
        // "Fit" only with a track loaded; "center" alone is then in the middle
        box.appendChild(viewButton(state.hasRef ? 'mcenter' : 'mmid', 'center'));
        if (state.hasRef) box.appendChild(viewButton('mfit', 'fit'));
    }

    // Tap beside the buttons: cancel a pending confirmation, or close the menu
    $('menu').addEventListener('click', function (ev) {
        ev.stopPropagation();
        if (armed) { armed = null; drawMenu(); } else closeMenu();
    });

    function openMenu() {
        armed = null;
        menuItems = true;
        $('menu').style.display = 'block';
        document.body.className += ' menuOpen';
        // In the browser, the watch's Back key goes back in the page history: an extra history entry
        // while the menu is open makes Back close the menu (see 'popstate') instead of leaving the map
        if (inBrowser && !(history.state && history.state.blrMenu)) {
            try { history.pushState({ blrMenu: 1 }, ''); } catch (e) { /* old browser */ }
        }
        drawMenu();
    }

    function closeMenu() {
        menuItems = null;
        armed = null;
        $('menu').style.display = 'none';
        document.body.className = document.body.className.replace(/ ?menuOpen/g, '');
        // Menu closed by a tap: drop the history entry added when it opened
        if (history.state && history.state.blrMenu) history.back();
    }

    function runAction(act) {
        closeMenu();
        Link.send({ t: 'cmd', action: act }, function (ok) {
            if (ok) {
                if (act === 'center') centering = true;
                vibrate(OK_PULSE);
            } else {
                vibrate(ALARM);
                showAlert(I18n.t('notSent'), false);
            }
        });
    }

    // Bezel: zoom (clockwise = zoom in); ignored while the menu is open
    document.addEventListener('rotarydetent', function (ev) {
        if (menuItems) return;
        var delta = ev.detail.direction === 'CW' ? 1 : -1;
        Link.send({ t: 'zoom', delta: delta });
        showZoomTip(delta);
    });

    // Browser: the watch's Back key went back past the menu's history entry: close the menu
    window.addEventListener('popstate', function () { if (menuItems) closeMenu(); });

    // Tizen app: the back key opens / closes the menu
    document.addEventListener('tizenhwkey', function (ev) {
        var name = ev.keyName || (ev.detail && ev.detail.keyName);
        if (name !== 'back') return;
        if (menuItems) closeMenu(); else openMenu();
    });

    // ------------------------------------------------------------------ web browser: bezel = page scroll, tap = menu

    /** True once the browser delivers real bezel events: then the page scroll is no longer counted. */
    var nativeBezel = false;
    document.addEventListener('rotarydetent', function (ev) {
        if (!(ev.detail && ev.detail.fromScroll)) nativeBezel = true;
    }, true);

    function detent(delta) {
        if (nativeBezel) return;
        document.dispatchEvent(new CustomEvent('rotarydetent', { detail: { direction: delta > 0 ? 'CW' : 'CCW', fromScroll: true } }));
    }

    if (inBrowser) {
        // A tall invisible page: the browser scrolls it with the bezel, we turn each scroll into a detent
        document.documentElement.style.overflowY = 'scroll';
        document.body.style.overflow = 'visible';
        document.body.style.height = '20000px';
        // One bezel click scrolls the page by a fixed distance (in several events, animated).
        // Detents are counted from the distance only, no timing: every PX_PER_DETENT pixels = one detent.
        // ?px=NN in the address overrides it, to tune on the watch.
        var MID = 10000, FAR = 8000;
        var pxParam = /[?&]px=(\d+)/.exec(location.search);
        var PX_PER_DETENT = pxParam ? +pxParam[1] : 120; // measured on the SM-R800: 5 clicks = 600 px
        var lastY = MID, acc = 0, loadedAt = Date.now();
        window.bezelPx = 0; // total pixels scrolled, shown by ?debug to measure one click
        window.scrollTo(0, MID);
        window.addEventListener('scroll', function () {
            var y = window.scrollY, d = y - lastY;
            lastY = y;
            // A huge jump is not the bezel (page reload puts the scroll back to the top...),
            // nor is the page settling in the middle just after loading
            if (Math.abs(d) > 2000 || Date.now() - loadedAt < 1500) {
                acc = 0;
            } else {
                window.bezelPx += d;
                acc += d;
                // Bezel clockwise scrolls down
                while (acc >= PX_PER_DETENT) { acc -= PX_PER_DETENT; detent(1); }
                while (acc <= -PX_PER_DETENT) { acc += PX_PER_DETENT; detent(-1); }
            }
            // Far from the middle: jump back (the jump itself is not counted)
            if (Math.abs(y - MID) > FAR) { lastY = MID; window.scrollTo(0, MID); }
        });
        // Tap: open the menu (no back key in the browser); tapping an item chooses it
        document.addEventListener('click', function (ev) {
            if (menuItems || (ev.target && ev.target.id === 'dbg')) return;
            if (Date.now() - justDragged < 500) return; // end of a drag, not a tap
            openMenu();
        });
    }

    // ------------------------------------------------------------------ screen on / off (battery)

    document.addEventListener('visibilitychange', function () {
        var on = !document.hidden;
        // Screen back on: the phone sends a map at once; don't take the silence for a lost link
        // Screen back on: the Wi-Fi may need a while to come back, give it the full delay
        if (on) lastMsg = Math.max(lastMsg, Date.now());
        Link.send({ t: 'screen', on: on });
    });

    // ------------------------------------------------------------------ diagnostics (?debug in the address)
    // Shows which events the browser really delivers: compass, bezel, keys

    if (location.search.indexOf('debug') >= 0) {
        var dbg = document.createElement('div');
        dbg.id = 'dbg';
        dbg.addEventListener('click', function () { vibrate(500); n.tap++; });
        dbg.style.cssText = 'position:fixed;top:120px;left:40px;right:40px;z-index:8;font:15px monospace;' +
            'color:#0f0;background:rgba(0,0,0,.75);padding:6px;border-radius:8px;white-space:pre';
        document.body.appendChild(dbg);
        var n = { ori: 0, abs: 0, rot: 0, key: 0, wheel: 0, scroll: 0, tap: 0 }, lastAlpha = '-', lastKey = '-', lastRot = '-';
        window.addEventListener('scroll', function () { n.scroll++; });
        window.addEventListener('deviceorientation', function (e) { n.ori++; lastAlpha = e.alpha === null ? 'null' : Math.round(e.alpha); });
        window.addEventListener('deviceorientationabsolute', function (e) { n.abs++; lastAlpha = e.alpha === null ? 'null' : Math.round(e.alpha); });
        document.addEventListener('rotarydetent', function (e) { n.rot++; lastRot = e.detail && e.detail.direction; });
        document.addEventListener('tizenhwkey', function (e) { n.key++; lastKey = e.keyName; });
        window.addEventListener('wheel', function () { n.wheel++; });
        document.addEventListener('keydown', function (e) { n.key++; lastKey = 'kd:' + e.keyCode; });
        setInterval(function () {
            dbg.textContent = 'orient ' + n.ori + ' abs ' + n.abs + ' a=' + lastAlpha +
                '\nlunette ' + n.rot + ' ' + lastRot + ' wheel ' + n.wheel + ' scroll ' + n.scroll +
                '\npixels ' + Math.round(window.bezelPx || 0) +
                '\nappui vibre: ' + n.tap +
                '\ntouches ' + n.key + ' ' + lastKey +
                '\ntizen ' + (typeof tizen) + ' vib ' + (typeof navigator.vibrate);
        }, 500);
    }

    tick();
    setInterval(tick, 1000);
    Link.send({ t: 'hello' });
})();
