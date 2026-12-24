module.exports = function (context) {
    const fs = require('fs');
    const path = require('path');

    const projectRoot = context.opts.projectRoot;
    const manifestPath = path.join(projectRoot, 'platforms', 'android', 'app', 'src', 'main', 'AndroidManifest.xml');
    if (!fs.existsSync(manifestPath)) {
        console.log('AndroidManifest.xml not found — skipping stopWithTask');
        return;
    }

    const configPath = path.join(projectRoot, 'config.xml');
    const sticky = fs.existsSync(configPath) && readSticky(fs.readFileSync(configPath, 'utf8'));
    const stopWithTask = sticky ? 'false' : 'true';
    const serviceName = 'io.globules.cordova.plugin.ForegroundService';
    let manifest = fs.readFileSync(manifestPath, 'utf8');
    const original = manifest;

    if (serviceSpans(manifest, serviceName).length === 0) {
        console.warn('ForegroundService is missing from AndroidManifest.xml. Remove and re-add this plugin, then prepare again.');
        return;
    }

    manifest = removeDuplicateServices(manifest, serviceName);
    manifest = setStopWithTask(manifest, serviceName, stopWithTask);

    if (manifest !== original) {
        fs.writeFileSync(manifestPath, manifest, 'utf8');
    }
    console.log('ForegroundService android:stopWithTask is ' + stopWithTask);
};

function readSticky(xml) {
    const tags = xml.match(/<preference\b[^>]*>/gi) || [];
    for (let i = 0; i < tags.length; i++) {
        const name = attr(tags[i], 'name');
        const value = attr(tags[i], 'value');
        if (name === 'BackgroundModeSticky') return String(value).toLowerCase() === 'true';
    }
    return false;
}

function attr(tag, attribute) {
    const match = new RegExp(attribute + '\\s*=\\s*["\']([^"\']*)["\']', 'i').exec(tag);
    return match ? match[1] : '';
}

function serviceSpans(xml, serviceName) {
    const spans = [];
    const tagRe = /<service\b[^>]*>/gi;
    let match;
    while ((match = tagRe.exec(xml)) !== null) {
        if (match[0].indexOf(serviceName) === -1) continue;
        const selfClosing = /\/\s*>$/.test(match[0]);
        let end = tagRe.lastIndex;
        if (!selfClosing) {
            const close = xml.indexOf('</service>', end);
            end = close === -1 ? end : close + '</service>'.length;
        }
        spans.push({ start: match.index, end: end, open: match[0], selfClosing: selfClosing });
    }
    return spans;
}

function removeDuplicateServices(xml, serviceName) {
    const spans = serviceSpans(xml, serviceName);
    if (spans.length < 2) return xml;
    for (let i = spans.length - 1; i >= 1; i--) {
        xml = xml.slice(0, spans[i].start) + xml.slice(spans[i].end);
    }
    return xml;
}

function setStopWithTask(xml, serviceName, value) {
    const spans = serviceSpans(xml, serviceName);
    if (spans.length === 0) return xml;
    const open = spans[0].open;
    const attrRe = /android:stopWithTask\s*=\s*["'][^"']*["']/;
    const replacement = 'android:stopWithTask="' + value + '"';
    const updatedOpen = attrRe.test(open)
        ? open.replace(attrRe, replacement)
        : open.replace(/\s*\/?>$/, ' ' + replacement + (spans[0].selfClosing ? ' />' : '>'));
    return xml.slice(0, spans[0].start) + updatedOpen + xml.slice(spans[0].start + open.length);
}
