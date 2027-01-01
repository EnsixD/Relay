// ES5 for WinHTTP and desktop PAC evaluators. Never resolve hostnames here.
function relayIP(host) {
    var parts, bytes = [], i, n, halves, left, right;
    if (host.indexOf(":") < 0) {
        if (!/^\d{1,3}(\.\d{1,3}){3}$/.test(host)) return null;
        parts = host.split(".");
        for (i = 0; i < 4; i++) {
            n = +parts[i];
            if (n > 255) return null;
            bytes.push(n);
        }
        return bytes;
    }
    if (host.indexOf(".") >= 0) {
        i = host.lastIndexOf(":") + 1;
        parts = relayIP(host.substring(i));
        if (!parts) return null;
        host = host.substring(0,i) + (parts[0]*256+parts[1]).toString(16) +
            ":" + (parts[2]*256+parts[3]).toString(16);
    }
    halves = host.split("::");
    if (halves.length > 2) return null;
    left = halves[0] ? halves[0].split(":") : [];
    right = halves[1] ? halves[1].split(":") : [];
    if (halves.length === 2) {
        if (left.length + right.length >= 8) return null;
        while (left.length + right.length < 8) left.push("0");
    }
    parts = left.concat(right);
    if (parts.length !== 8) return null;
    for (i = 0; i < 8; i++) {
        if (!/^[0-9a-f]{1,4}$/.test(parts[i])) return null;
        n = parseInt(parts[i],16);
        bytes.push(n >> 8, n & 255);
    }
    return bytes.slice(0,12).join(".") === "0.0.0.0.0.0.0.0.0.0.255.255" ? bytes.slice(12) : bytes;
}

function relayRange(ip) {
    var width = ip.length, table = width === 4 ? relayIndex.v4 : relayIndex.v6;
    var alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    // Decode just the bytes touched by binary search, including unaligned records.
    function compare(offset) {
        for (var j = 0; j < width; j++) {
            var bit = (offset + j) * 8, k = Math.floor(bit / 6);
            var pair = alphabet.indexOf(table.charAt(k))*64 + alphabet.indexOf(table.charAt(k+1));
            var diff = ip[j] - ((pair >> (4 - bit % 6)) & 255);
            if (diff) return diff;
        }
        return 0;
    }
    var lo = 0, hi = Math.floor(table.length * 3 / (8 * width)) - 1;
    while (lo <= hi) {
        var mid = (lo + hi) >> 1, start = mid * width * 2;
        if (compare(start) < 0) hi = mid - 1;
        else if (compare(start + width) > 0) lo = mid + 1;
        else return true;
    }
    return false;
}

function relayDirect(host) {
    var ip = relayIP(host), name = host, dot, i;
    if (ip) return relayRange(ip);
    if (relayIndex.exact[host] === true) return true;
    while (name) {
        if (relayIndex.suffix[name] === true) return true;
        dot = name.indexOf(".");
        if (dot < 0) break;
        name = name.substring(dot + 1);
    }
    for (i = 0; i < relayIndex.patterns.length; i++) {
        if (new RegExp(relayIndex.patterns[i]).test(host)) return true;
    }
    return false;
}
