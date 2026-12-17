// Loading the page for a test.
//
// The simulator pulls the engine in with a relative <script src="boost_engine.js">. jsdom is given
// a URL it cannot fetch from, and the Chrome probe is written to a temporary directory, so in both
// harnesses the engine file is read from disk and inlined before the HTML is parsed. run.js writes
// HEAD's engine beside HEAD's page for regress.js, so the same holds there.
const fs = require('fs');
const path = require('path');

// The page's HTML with every local <script src> replaced by its contents.
function simHtml(file) {
  const dir = path.dirname(path.resolve(file));
  return fs.readFileSync(file, 'utf8').replace(
    /<script src="([^"/:]+\.js)"><\/script>/g,
    (whole, src) => {
      const p = path.join(dir, src);
      return fs.existsSync(p) ? '<script>\n' + fs.readFileSync(p, 'utf8') + '\n</script>' : whole;
    });
}

// jsdom has no canvas. The stub has to be in place before the page's scripts run, since the last
// thing the page does on load is draw.
function stubCanvas(w) {
  w.HTMLCanvasElement.prototype.getContext = () => new Proxy({}, {
    get: (_t, k) => k === 'measureText' ? () => ({ width: 10 })
      : (k === 'createLinearGradient' || k === 'createRadialGradient') ? () => ({ addColorStop() {} })
        : k === 'canvas' ? { width: 600, height: 300, style: {} }
          : typeof k === 'string' ? () => {} : undefined,
    set: () => true,
  });
}

// The page's window, with its scripts run.
function loadWindow(file) {
  const { JSDOM } = require('jsdom');
  return new JSDOM(simHtml(file), {
    runScripts: 'dangerously', pretendToBeVisual: true, url: 'https://example.invalid/',
    beforeParse: stubCanvas,
  }).window;
}

module.exports = { simHtml, stubCanvas, loadWindow };
