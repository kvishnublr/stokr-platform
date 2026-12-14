// ui_audit.cjs: loads every page and tab of the live site in a real browser with a short-lived admin token and prints
// only problems: JS errors, failed API calls, and visible NaN / undefined / Infinity / [object Object] text.
// Clicks only an allowlist of tab buttons, never action buttons. Prints no secrets (Actions logs are public).
const { chromium } = require('playwright');
const BASE = process.env.SITE || 'https://stokr.in';
const TOKEN = process.env.UI_TOKEN;
const PAGES = [
  ['/', []], ['/paper', []], ['/backtest', []], ['/rotation', []],
  ['/mispricing', ['Live', 'Results', 'Gap history', 'Expiry day', 'How it works']],
  ['/positions', ['Weekly plan', 'Expiry books', 'NIFTY', 'SENSEX', 'BANKNIFTY', 'FINNIFTY', 'MIDCPNIFTY', 'BANKEX', 'Table', 'Cards', 'Reversals', 'Buybacks', 'Strategy engine', 'Live']],
  ['/buybacks', []], ['/strategies', []], ['/data', []], ['/arbitrage', []], ['/brokers', []], ['/admin/users', []], ['/admin/kill-switch', []],
];
(async () => {
  if (!TOKEN) { console.log('no token'); process.exit(1); }
  const b = await chromium.launch();
  let problems = 0;
  for (const theme of ['light', 'dark']) {
    for (const width of [1440, 390]) {
      const ctx = await b.newContext({ viewport: { width, height: 900 } });
      const p = await ctx.newPage();
      const issues = [];
      p.on('pageerror', (e) => issues.push(`JS error: ${e.message.slice(0, 200)}`));
      p.on('console', (m) => { if (m.type() === 'error') issues.push(`console: ${m.text().slice(0, 200)}`); });
      p.on('response', (r) => { const u = new URL(r.url()); if (u.pathname.startsWith('/api/') && r.status() >= 400) issues.push(`API ${r.status()} ${r.request().method()} ${u.pathname}`); });
      p.on('requestfailed', (r) => { const u = new URL(r.url()); if (u.pathname.startsWith('/api/')) issues.push(`API failed ${u.pathname}: ${r.failure()?.errorText}`); });
      await p.goto(BASE + '/login');
      await p.evaluate(([t, th]) => { localStorage.setItem('token', t); localStorage.setItem('stokr-theme', th); localStorage.removeItem('mp-tab'); }, [TOKEN, theme]);
      for (const [path, tabs] of PAGES) {
        const start = issues.length;
        await p.goto(BASE + path, { waitUntil: 'load', timeout: 60000 }).catch((e) => issues.push(`load: ${e.message.slice(0, 120)}`));
        await p.waitForTimeout(2500);
        const check = async (where) => {
          const text = await p.evaluate(() => document.body.innerText);
          for (const line of text.split('\n')) if (/\bNaN\b|\bundefined\b|\bInfinity\b|\[object Object\]|Invalid Date/.test(line)) issues.push(`text on ${where}: "${line.trim().slice(0, 140)}"`);
          const overflow = await p.evaluate(() => document.documentElement.scrollWidth - window.innerWidth);
          if (overflow > 4) issues.push(`horizontal scroll ${overflow}px on ${where}`);
        };
        await check(path);
        for (const t of tabs) {
          const btn = p.locator(`main button:text-is("${t}"), button:text-is("${t}")`).first();
          if (!(await btn.count())) continue;
          await btn.click({ timeout: 5000 }).catch(() => {});
          await p.waitForTimeout(2200);
          await check(`${path} › ${t}`);
        }
        const mine = [...new Set(issues.slice(start))];
        if (mine.length) { problems += mine.length; console.log(`[${theme} ${width}] ${path}`); mine.forEach((m) => console.log('   ' + m)); }
      }
      await ctx.close();
    }
  }
  console.log(problems ? `== ${problems} problem line(s)` : '== no problems found');
  await b.close();
})();
