import {
  DISCOVERY_SITES,
  ORES,
  ORE_IDS,
  PILOTS,
  SECTORS,
  SHIP_SKINS,
  UPGRADES,
  WEAPONS,
  type OreId,
  type PilotId,
  type ShipSkinId,
  type UpgradeId,
  type WeaponId,
} from './data';
import { sfx } from './audio';
import { oreIcon } from './oreart';
import { priceOf, targetMult, type MarketState } from './market';
import type { Account } from './cloud';
import { loadSettings, saveSettings, type ControlAction } from './settings';
import {
  CAMPAIGN_SHIPS,
  campaignOver,
  canBuyUpgrade,
  cargoTotal,
  refuelCost,
  repairCost,
  upgradeCost,
  newSave,
  statsFor,
  type Cargo,
  type Contract,
  type SaveData,
  type ShipStats,
  expeditionsUnlocked,
} from './progress';
import {
  COMPANY_UPGRADES,
  MILESTONES,
  companyCost,
  type CompanyState,
  type CompanyUpgradeId,
  type RunReport,
} from './company';
import { shopArt } from './shopart';
import { PERKS, claimsFor, type PerkDef, type PerkId, type RunEnd } from './run';
import type { VoyageInfo } from './voyage';
import { escapeHtml } from './html';
import { newPasswordProblem } from './password';

const root = (): HTMLElement => document.getElementById('ui') as HTMLElement;
const el = (id: string): HTMLElement => document.getElementById(id) as HTMLElement;

export const money = (n: number): string => '$' + Math.round(n).toLocaleString('en-US');

interface HudState {
  hull: number;
  hullMax: number;
  shield: number;
  shieldMax: number;
  fuel: number;
  fuelMax: number;
  cargo: Cargo;
  cargoMax: number;
  money: number;
  /** Campaign ships left, or null where there is no limit. */
  ships: number | null;
  place: string;
  earned: number;
  goal: number;
  contracts: Contract[];
  clock: number;
  market: MarketState;
  boss: { hp: number; max: number; name: string } | null;
  mission: { description: string; progress: number; target: number; complete: boolean };
  discoveries: number;
  discoveryTotal: number;
  pulse: { key: string; wait: number };
}

export interface ShopApi {
  save: SaveData;
  info(): VoyageInfo;
  market: MarketState;
  cargo(): Cargo;
  hull(): number;
  fuel(): number;
  stats(): ShipStats;
  clock(): number;
  offers(): Contract[];
  active(): Contract[];
  gateReady(): boolean;
  sell(ore: OreId | 'all'): void;
  repair(): void;
  refuel(): void;
  service(): void;
  buy(id: UpgradeId): void;
  accept(id: number): void;
  deliver(): void;
  refresh(): void;
  launch(): void;
}

const cache = new Map<string, string>();
function setText(id: string, v: string, target?: HTMLElement): void {
  if (cache.get(id) === v) return;
  cache.set(id, v);
  (target ?? el(id)).textContent = v;
}
function setWidth(id: string, pct: number): void {
  const v = Math.max(0, Math.min(100, pct)).toFixed(1) + '%';
  const key = id + ':w';
  if (cache.get(key) === v) return;
  cache.set(key, v);
  el(id).style.width = v;
}

/** The text name of a picture-only element (pixel icons, bars), rewritten only when it changes. */
function setLabel(id: string, label: string): void {
  const key = id + ':label';
  if (cache.get(key) === label) return;
  cache.set(key, label);
  el(id).setAttribute('aria-label', label);
}

let hudBuilt = false;
let shopApi: ShopApi | null = null;
let shopTimer = 0;
let pressed = false;
let shopHtml = '';
let shopTab = '';

// 7x6 / 7x7 pixel icons, drawn as crisp SVG rects like inventory sprites
const HEART = ['.XX.XX.', 'XXXXXXX', 'XXXXXXX', '.XXXXX.', '..XXX..', '...X...'];
const BOLT = ['....XX.', '...XX..', '..XX...', '.XXXXX.', '...XX..', '..XX...', '.XX....'];
const iconCache = new Map<string, string>();
function pixelIcon(rows: string[], on: string, frac: number): string {
  const key = `${on}:${frac}`;
  let svg = iconCache.get(key);
  if (!svg) iconCache.set(key, (svg = drawIcon(rows, on, frac)));
  return svg;
}
function drawIcon(rows: string[], on: string, frac: number): string {
  const h = rows.length;
  const w = rows[0].length;
  let out = '';
  const at = (x: number, y: number): boolean => y >= 0 && y < h && x >= 0 && x < w && rows[y][x] === 'X';
  for (let y = -1; y <= h; y++) {
    for (let x = -1; x <= w; x++) {
      if (at(x, y)) {
        const lit = x + 0.5 <= frac * w;
        out += `<rect x="${x + 1}" y="${y + 1}" width="1" height="1" fill="${lit ? on : '#3a3a3a'}"/>`;
      } else if (at(x - 1, y) || at(x + 1, y) || at(x, y - 1) || at(x, y + 1)) {
        out += `<rect x="${x + 1}" y="${y + 1}" width="1" height="1" fill="#000"/>`;
      }
    }
  }
  return `<svg viewBox="0 0 ${w + 2} ${h + 2}" shape-rendering="crispEdges" aria-hidden="true">${out}</svg>`;
}
function iconRow(rows: string[], on: string, value: number, max: number): string {
  const n = 10;
  const per = max / n;
  let html = '';
  for (let i = 0; i < n; i++) {
    const f = Math.max(0, Math.min(1, (value - i * per) / per));
    html += pixelIcon(rows, on, f > 0.75 ? 1 : f > 0.25 ? 0.5 : 0);
  }
  return html;
}

function buildHud(): void {
  if (hudBuilt) return;
  hudBuilt = true;
  const h = document.createElement('div');
  h.id = 'hud';
  h.className = 'hidden';
  const slots = Array.from({ length: 9 }, (_, i) => {
    const o = ORE_IDS[i];
    if (!o) return '<div class="slot"></div>';
    return `<div class="slot" id="slot-${o}" role="img" aria-label="${escapeHtml(ORES[o].name)}" title="${escapeHtml(ORES[o].name)}">${oreIcon(o, 'ic')}<b class="n"></b></div>`;
  }).join('');
  h.innerHTML = `
    <div id="hurt"></div>
    <div id="flare"></div>
    <div id="topleft">
    <div id="bar" class="plate">
      <div class="cash"><span id="money"></span></div>
      <div id="sector-name"></div>
      <div id="goal-text" class="dimt"></div>
      <div id="mission-text" role="status" aria-live="polite"></div>
      <div id="v-cargo" class="dimt"></div>
      <div id="v-ships"></div>
      <div id="v-pulse"></div>
    </div>
    <div id="toasts" aria-live="polite"></div>
    </div>
    <div class="win contracts"><div class="wt"><span>CONTRACTS</span><button id="discovery-log" type="button" aria-label="Open discovery log">LOG <span id="discovery-count">0/0</span></button></div><div class="wb" id="contracts"></div></div>
    <canvas id="minimap" width="128" height="128" role="img" aria-label="Sector map"></canvas>
    <div id="bossbar" class="hidden"><span id="boss-name"></span><div class="track"><i id="b-boss"></i></div></div>
    <div id="banner" class="hidden"></div>
    <div id="hint" class="hidden"></div>
    <div id="pricebar" class="plate"><div class="pl">PRICES</div><div id="ticker"></div></div>
    <div class="keys" id="keys">WASD move | Shift turbo | Space fire | J/L aim | E dock / gate | Esc pause | M mute</div>
    <div id="dock">
      <div class="vitals"><div id="hearts" class="icons" role="img" aria-label="Hull"></div><div id="bolts" class="icons" role="img" aria-label="Fuel"></div></div>
      <div id="shield-bar" class="xp shield hidden" role="img" aria-label="Shield"><i id="b-shield"></i></div>
      <div class="xp" title="Sector quota" aria-hidden="true"><i id="b-goal"></i></div>
      <div id="hotbar">${slots}</div>
    </div>`;
  root().appendChild(h);
}

export const hud = {
  show(): void {
    buildHud();
    cache.clear();
    el('hud').classList.remove('hidden');
    el('toasts').innerHTML = '';
    el('banner').classList.add('hidden');
    const settings = loadSettings();
    const keyLabel = (key: string): string => KEY_LABELS[key] ?? key;
    setText(
      'keys',
      `${keyLabel(settings.bindings.up)} ${keyLabel(settings.bindings.left)} ${keyLabel(settings.bindings.down)} ${keyLabel(settings.bindings.right)} move | ${keyLabel(settings.bindings.boost)} boost | ${keyLabel(settings.bindings.fire)} fire | ${keyLabel(settings.bindings.aimLeft)}/${keyLabel(settings.bindings.aimRight)} aim | ${keyLabel(settings.bindings.interact)} dock | ${keyLabel(settings.bindings.pause)} pause`,
    );
    window.setTimeout(() => el('keys')?.classList.add('fade'), 25000);
  },
  hide(): void {
    if (!hudBuilt) return;
    el('hud').classList.add('hidden');
  },
  minimap(): CanvasRenderingContext2D {
    return (el('minimap') as HTMLCanvasElement).getContext('2d') as CanvasRenderingContext2D;
  },
  update(s: HudState): void {
    const used = cargoTotal(s.cargo);
    const hearts = iconRow(HEART, '#d83a3a', s.hull, s.hullMax);
    const bolts = iconRow(BOLT, '#e0a82e', s.fuel, s.fuelMax);
    if (cache.get('hearts') !== hearts) {
      cache.set('hearts', hearts);
      el('hearts').innerHTML = hearts;
    }
    if (cache.get('bolts') !== bolts) {
      cache.set('bolts', bolts);
      el('bolts').innerHTML = bolts;
    }
    setLabel('hearts', `Hull ${Math.ceil(s.hull)} of ${Math.round(s.hullMax)}`);
    setLabel('bolts', `Fuel ${Math.ceil(s.fuel)} of ${Math.round(s.fuelMax)}`);
    if (s.shieldMax > 0) setLabel('shield-bar', `Shield ${Math.ceil(s.shield)} of ${Math.round(s.shieldMax)}`);
    for (const o of ORE_IDS) {
      const slot = el(`slot-${o}`);
      setLabel(`slot-${o}`, `${ORES[o].name}: ${s.cargo[o]} in the hold`);
      slot.classList.toggle('has', s.cargo[o] > 0);
      setText(`slot-${o}:n`, s.cargo[o] > 0 ? String(s.cargo[o]) : '', slot.querySelector('.n') as HTMLElement);
    }
    setText('money', money(s.money));
    setWidth('b-goal', (s.earned / s.goal) * 100);
    el('shield-bar').classList.toggle('hidden', s.shieldMax <= 0);
    if (s.shieldMax > 0) setWidth('b-shield', (s.shield / s.shieldMax) * 100);
    setText('goal-text', s.earned >= s.goal ? 'Quota met' : `Quota ${money(s.earned)} / ${money(s.goal)}`);
    setText('sector-name', s.place);
    setText('mission-text', `${s.mission.complete ? 'DONE' : 'MISSION'} ${s.mission.description} - ${s.mission.progress}/${s.mission.target}`);
    setText('discovery-count', `${s.discoveries}/${s.discoveryTotal}`);
    setText('v-cargo', `Hold ${used} / ${s.cargoMax}`);
    el('v-cargo').classList.toggle('full', used >= s.cargoMax);
    el('v-ships').classList.toggle('hidden', s.ships === null);
    if (s.ships !== null) setText('v-ships', `Ships ${s.ships} / ${CAMPAIGN_SHIPS}`);
    const ready = s.pulse.wait <= 0;
    setText('v-pulse', ready ? `Pulse ready (${KEY_LABELS[s.pulse.key] ?? s.pulse.key})` : `Pulse ${Math.ceil(s.pulse.wait)}s`);
    el('v-pulse').classList.toggle('cooling', !ready);
    const csh = s.contracts
      .map((c) => {
        const left = Math.max(0, Math.round(c.deadline - s.clock));
        const m = Math.floor(left / 60);
        const sc = String(left % 60).padStart(2, '0');
        return `<div class="ct"><b style="color:${escapeHtml(ORES[c.ore].css)}">${c.qty} ${escapeHtml(ORES[c.ore].name)}</b><span>${money(c.reward)}</span><em>${m}:${sc}</em></div>`;
      })
      .join('');
    const cshown = csh || '<div class="empty">No active contracts. Pick some up at the station.</div>';
    if (cache.get('ct') !== cshown) {
      cache.set('ct', cshown);
      el('contracts').innerHTML = cshown;
    }
    const tk = ORE_IDS.map((o) => {
      const p = s.market.prices[o];
      const pv = s.market.prev[o];
      const ch = ((p - pv) / pv) * 100;
      const cls = ch > 0.4 ? 'up' : ch < -0.4 ? 'down' : '';
      const sign = ch > 0.4 ? '+' : '';
      const ev = targetMult(s.market, o) !== 1 ? ' ev' : '';
      // one name for the whole item: on a phone the name text is hidden and only the icon is left
      const trend = ch > 0.4 || ch < -0.4 ? `${ch > 0 ? 'up' : 'down'} ${Math.abs(Math.round(ch))} percent` : 'steady';
      const said = `${ORES[o].name} ${money(priceOf(s.market, o))}, ${trend}`;
      return `<div class="tk${ev}" role="img" aria-label="${escapeHtml(said)}">${oreIcon(o)}<span>${escapeHtml(ORES[o].name)}</span><b>${money(priceOf(s.market, o))}</b><em class="${cls}">${sign}${ch.toFixed(0)}%</em></div>`;
    }).join('');
    const tkFull = tk + (s.market.events.length ? `<div class="evt">${s.market.events.map((e) => escapeHtml(e.label)).join(' / ')}</div>` : '');
    if (cache.get('tk') !== tkFull) {
      cache.set('tk', tkFull);
      el('ticker').innerHTML = tkFull;
    }
    const bb = el('bossbar');
    if (s.boss) {
      bb.classList.remove('hidden');
      setText('boss-name', s.boss.name.toUpperCase());
      setWidth('b-boss', (s.boss.hp / s.boss.max) * 100);
    } else bb.classList.add('hidden');
  },
  toast(msg: string, kind: 'info' | 'good' | 'bad' | 'market' = 'info'): void {
    if (!hudBuilt) return;
    const box = el('toasts');
    const t = document.createElement('div');
    t.className = `toast ${kind}`;
    t.textContent = msg;
    box.appendChild(t);
    while (box.children.length > 5) box.removeChild(box.firstChild as Node);
    window.setTimeout(() => t.classList.add('out'), 4200);
    window.setTimeout(() => t.remove(), 4800);
  },
  banner(msg: string | null, kind: 'warn' | 'danger' | 'good' = 'warn'): void {
    if (!hudBuilt) return;
    const b = el('banner');
    if (!msg) {
      b.classList.add('hidden');
      return;
    }
    b.className = kind;
    b.textContent = msg;
  },
  hint(msg: string | null): void {
    if (!hudBuilt) return;
    const h = el('hint');
    if (!msg) {
      h.classList.add('hidden');
      return;
    }
    h.classList.remove('hidden');
    setText('hint', msg);
  },
  flare(level: number): void {
    if (!hudBuilt) return;
    el('flare').style.opacity = String(Math.max(0, Math.min(1, level)));
  },
  hurt(): void {
    if (!hudBuilt) return;
    const h = el('hurt');
    h.style.transition = 'none';
    h.style.opacity = '0.5';
    void h.offsetWidth;
    h.style.transition = 'opacity 0.45s ease-out';
    h.style.opacity = '0';
  },
};

interface OverlayButton {
  label: string;
  primary?: boolean;
  onClick: () => void;
}

let overlayEl: HTMLElement | null = null;
let releaseFocus: (() => void) | null = null;

const FOCUSABLE = 'a[href], button, input, select, textarea, [tabindex]';

/** The controls Tab can reach inside a dialog right now: not disabled, not hidden. */
function focusableIn(dialog: HTMLElement): HTMLElement[] {
  return Array.from(dialog.querySelectorAll<HTMLElement>(FOCUSABLE)).filter(
    (node) => !node.hasAttribute('disabled') && node.tabIndex >= 0 && node.getClientRects().length > 0,
  );
}

/**
 * Keeps Tab (and Shift+Tab) inside a modal dialog until closeOverlay, then gives focus back to what
 * had it when the dialog opened. With onEscape, Escape calls it instead of reaching the game's own
 * key handler. Only Tab and that Escape are touched; every other key goes on to the game as before.
 */
function trapFocus(dialog: HTMLElement, onEscape?: () => void): void {
  releaseFocus?.();
  const active = document.activeElement;
  const opener = active instanceof HTMLElement && active !== document.body ? active : null;
  const onKey = (event: KeyboardEvent): void => {
    if (event.key === 'Escape' && onEscape) {
      event.preventDefault();
      event.stopPropagation();
      onEscape();
      return;
    }
    if (event.key !== 'Tab') return;
    const nodes = focusableIn(dialog);
    if (!nodes.length) {
      event.preventDefault();
      return;
    }
    const first = nodes[0];
    const last = nodes[nodes.length - 1];
    const at = document.activeElement;
    if (!dialog.contains(at)) {
      event.preventDefault();
      (event.shiftKey ? last : first).focus();
    } else if (event.shiftKey && at === first) {
      event.preventDefault();
      last.focus();
    } else if (!event.shiftKey && at === last) {
      event.preventDefault();
      first.focus();
    }
  };
  document.addEventListener('keydown', onKey, true);
  releaseFocus = () => {
    document.removeEventListener('keydown', onKey, true);
    releaseFocus = null;
    if (opener?.isConnected) opener.focus({ preventScroll: true });
  };
}

export function closeOverlay(): void {
  overlayEl?.remove();
  overlayEl = null;
  releaseFocus?.();
}

export function showOverlay(title: string, body: string, buttons: OverlayButton[], extra = ''): void {
  closeOverlay();
  const o = document.createElement('div');
  o.className = 'overlay';
  o.innerHTML = `<div class="win card" role="dialog" aria-modal="true" aria-label="${escapeHtml(title)}"><div class="wt">${escapeHtml(title)}</div><div class="wb"><p>${body}</p>${extra}<div class="btns"></div></div></div>`;
  const box = o.querySelector('.btns') as HTMLElement;
  for (const b of buttons) {
    const btn = document.createElement('button');
    btn.textContent = b.label;
    if (b.primary) btn.className = 'primary';
    btn.addEventListener('click', b.onClick);
    box.appendChild(btn);
  }
  root().appendChild(o);
  overlayEl = o;
  trapFocus(o.firstElementChild as HTMLElement);
  (box.querySelector('button.primary') as HTMLElement | null)?.focus();
}

export function showPerkPick(opts: {
  depth: number;
  offer: PerkDef[];
  rerolls: number;
  onPick: (id: PerkId) => void;
  onReroll: () => void;
  onMenu: () => void;
}): void {
  const choices = opts.offer
    .map((perk) => `<button type="button" data-perk="${escapeHtml(perk.id)}"><b>${escapeHtml(perk.name)}</b><span>${escapeHtml(perk.desc)}</span></button>`)
    .join('');
  const buttons: Parameters<typeof showOverlay>[2] = [];
  if (opts.rerolls > 0) buttons.push({ label: `Reroll (${opts.rerolls} left)`, onClick: opts.onReroll });
  buttons.push({ label: 'Save and quit', onClick: opts.onMenu });
  showOverlay(`DEPTH ${opts.depth} CLEARED`, 'Pick one upgrade. It lasts for the rest of this expedition.', buttons, `<div class="perks">${choices}</div>`);
  const nodes = document.querySelectorAll<HTMLButtonElement>('.overlay [data-perk]');
  nodes.forEach((node) => node.addEventListener('click', () => opts.onPick(node.dataset.perk as PerkId)));
  nodes[0]?.focus();
}

export function showGate(opts: {
  depth: number;
  earned: number;
  claims: number;
  lostClaims: number;
  hull: number;
  hullMax: number;
  onPush: () => void;
  onExtract: () => void;
  onMenu: () => void;
}): void {
  showOverlay(
    'PUSH ON OR EXTRACT',
    `Extract to bank <b>${opts.claims} Claims</b> and end the expedition.<br>
     Push on to depth ${opts.depth + 1} for more. If the ship is lost you bank only ${opts.lostClaims} of what you have now.`,
    [
      { label: `Push on to depth ${opts.depth + 1}`, primary: true, onClick: opts.onPush },
      { label: `Extract (+${opts.claims} Claims)`, onClick: opts.onExtract },
      { label: 'Save and quit', onClick: opts.onMenu },
    ],
    `<dl class="tally"><dt>Earned this expedition</dt><dd>${money(opts.earned)}</dd><dt>Hull</dt><dd>${opts.hull} / ${opts.hullMax}</dd></dl>`,
  );
}

export function showRunEnd(opts: { how: RunEnd; depth: number; report: RunReport; onAgain: () => void; onMenu: () => void }): void {
  const extra = opts.report.milestones.map((m) => `<dt>${escapeHtml(m.name)}</dt><dd>+${m.reward}</dd>`).join('');
  const depths = `${opts.depth} depth${opts.depth === 1 ? '' : 's'}`;
  showOverlay(
    opts.how === 'extract' ? 'EXTRACTED' : 'SHIP LOST',
    opts.how === 'extract'
      ? `You brought it home after clearing ${depths}.`
      : `The expedition ends after ${depths}. Your campaign is untouched.`,
    [
      { label: 'New expedition', primary: true, onClick: opts.onAgain },
      { label: 'Main menu', onClick: opts.onMenu },
    ],
    `<dl class="tally"><dt>Claims banked</dt><dd>+${opts.report.claims}</dd>${extra}</dl>`,
  );
}

export function showDiscoveryLog(save: SaveData, onClose: () => void): void {
  const rows = DISCOVERY_SITES.map((site) => {
    const found = save.discoveries.includes(site.id);
    const contents = found
      ? `<b>${escapeHtml(site.name)}</b> · ${escapeHtml(site.description)}`
      : 'Unidentified signal · Not recovered';
    return `<li class="${found ? 'found' : 'unknown'}"><span>Sector ${site.sector + 1}</span> ${contents}</li>`;
  }).join('');
  showOverlay(
    'DISCOVERY LOG',
    `${save.discoveries.length} / ${DISCOVERY_SITES.length} sites recovered. Sites are optional and do not block sector gates.<br>
     Map: white ship, orange station and gate, purple gravity well, blue planet, red pirate, gold salvage site.`,
    [{ label: 'Back to flight', primary: true, onClick: onClose }],
    `<ul class="discovery-log">${rows}</ul>`,
  );
}

export function applyGameSettings(settings = loadSettings()): void {
  const ui = root();
  ui.style.setProperty('--hud-scale', String(settings.hudScale));
  document.body.classList.toggle('reduced-motion', settings.reducedMotion);
  sfx.setVolume(settings.volume);
}

const CONTROL_LABELS: Record<ControlAction, string> = {
  up: 'Thrust up',
  down: 'Thrust down',
  left: 'Thrust left',
  right: 'Thrust right',
  fire: 'Fire',
  boost: 'Turbo',
  interact: 'Dock / interact',
  pause: 'Pause',
  mute: 'Mute audio',
  pulse: 'Pulse',
  aimLeft: 'Aim left',
  aimRight: 'Aim right',
};
const REBINDABLE_KEYS = ['W', 'A', 'S', 'D', 'UP', 'DOWN', 'LEFT', 'RIGHT', 'SPACE', 'SHIFT', 'E', 'ESC', 'M', 'N', 'Q', 'F', 'J', 'L'];
const KEY_LABELS: Record<string, string> = {
  UP: 'Arrow Up',
  DOWN: 'Arrow Down',
  LEFT: 'Arrow Left',
  RIGHT: 'Arrow Right',
  SPACE: 'Space',
  SHIFT: 'Shift',
  ESC: 'Escape',
};

export function showSettings(onClose: () => void = closeOverlay): void {
  closeOverlay();
  const settings = loadSettings();
  const keyOptions = (selected: string): string => REBINDABLE_KEYS.map((key) =>
    `<option value="${escapeHtml(key)}" ${key === selected ? 'selected' : ''}>${escapeHtml(KEY_LABELS[key] ?? key)}</option>`,
  ).join('');
  const bindings = (Object.keys(CONTROL_LABELS) as ControlAction[])
    .map((action) => `<label>${escapeHtml(CONTROL_LABELS[action])}<select data-binding="${escapeHtml(action)}">${keyOptions(settings.bindings[action])}</select></label>`)
    .join('');
  const overlay = document.createElement('div');
  overlay.className = 'overlay';
  overlay.innerHTML = `
    <section class="win settings-panel" role="dialog" aria-modal="true" aria-labelledby="settings-title">
      <div class="wt" id="settings-title">SETTINGS</div>
      <div class="wb settings-body">
        <div class="slider"><label for="setting-aimSensitivity">Aim sensitivity</label><output for="setting-aimSensitivity" data-value="aimSensitivity"></output>
          <input id="setting-aimSensitivity" type="range" min="0.25" max="2" step="0.05" data-setting="aimSensitivity">
        </div>
        <div class="slider"><label for="setting-volume">Audio volume</label><output for="setting-volume" data-value="volume"></output>
          <input id="setting-volume" type="range" min="0" max="1" step="0.05" data-setting="volume">
        </div>
        <div class="slider"><label for="setting-hudScale">HUD scale</label><output for="setting-hudScale" data-value="hudScale"></output>
          <input id="setting-hudScale" type="range" min="0.75" max="1.5" step="0.05" data-setting="hudScale">
        </div>
        <label class="check"><input type="checkbox" data-setting="screenShake"> Screen shake</label>
        <label class="check"><input type="checkbox" data-setting="reducedMotion"> Reduce flashes and motion</label>
        <label class="check"><input type="checkbox" data-setting="showTutorial"> Show launch tutorial</label>
        <h3>CONTROLS</h3>
        <div class="bindings">${bindings}</div>
        <div class="btns"><button class="primary" data-close>Done</button></div>
        <p class="settings-status" role="status" aria-live="polite"></p>
      </div>
    </section>`;
  root().appendChild(overlay);
  overlayEl = overlay;
  const status = overlay.querySelector<HTMLElement>('.settings-status')!;
  const persistSettings = (): void => {
    try {
      saveSettings(settings);
      applyGameSettings(settings);
      window.dispatchEvent(new CustomEvent('asteroid-breaker-settings-changed'));
      status.textContent = 'Settings saved.';
    } catch (error) {
      status.textContent = error instanceof Error ? error.message : 'Settings could not be saved.';
    }
  };
  for (const input of Array.from(overlay.querySelectorAll<HTMLInputElement>('[data-setting]'))) {
    const key = input.dataset.setting as 'aimSensitivity' | 'volume' | 'hudScale' | 'screenShake' | 'reducedMotion' | 'showTutorial';
    const isToggle = key === 'screenShake' || key === 'reducedMotion' || key === 'showTutorial';
    if (isToggle) input.checked = settings[key];
    else {
      input.value = String(settings[key]);
      const output = overlay.querySelector<HTMLOutputElement>(`[data-value="${key}"]`)!;
      const updateOutput = (): void => {
        output.value = key === 'volume' ? `${Math.round(Number(input.value) * 100)}%` : `${Number(input.value).toFixed(2)}×`;
        // read out as "50%", not as the raw 0.5
        input.setAttribute('aria-valuetext', output.value);
      };
      updateOutput();
      input.addEventListener('input', () => {
        settings[key] = Number(input.value);
        updateOutput();
        persistSettings();
      });
    }
    if (isToggle) input.addEventListener('change', () => {
      settings[key] = input.checked;
      persistSettings();
    });
  }
  for (const select of Array.from(overlay.querySelectorAll<HTMLSelectElement>('[data-binding]'))) {
    select.addEventListener('change', () => {
      settings.bindings[select.dataset.binding as ControlAction] = select.value;
      persistSettings();
    });
  }
  overlay.querySelector('[data-close]')?.addEventListener('click', onClose);
  // Escape closes the dialog the way Done does; the game's own Escape (pause) does not also run
  trapFocus(overlay.firstElementChild as HTMLElement, onClose);
  overlay.querySelector<HTMLSelectElement>('[data-binding]')?.focus();
}

export interface MenuActions {
  playAi: () => void;
  expedition: () => void;
  newGame: () => void;
  authenticate: (username: string, password: string, register: boolean, accepted: boolean) => Promise<{
    recoveryCode?: string;
    mustChangePassword: boolean;
  }>;
  recoverAccount: (username: string, recoveryCode: string, newPassword: string) => Promise<{ recoveryCode: string }>;
  changePassword: (currentPassword: string, newPassword: string) => Promise<void>;
  rotateRecoveryCode: (password: string) => Promise<string>;
  signOut: () => Promise<void>;
  signOutEverywhere: () => Promise<void>;
  deleteAccount: (password: string) => Promise<void>;
  selectPilot: (pilot: PilotId) => void;
  selectSkin: (skin: ShipSkinId) => void;
  selectWeapon: (weapon: WeaponId) => void;
  buyCompany: (id: CompanyUpgradeId) => void;
  /** redraws the menu from the current save and account */
  refresh: () => void;
  /** offered next to the menu notice when the last online request failed */
  retry?: () => void;
  passwordChangeRequired: boolean;
}

type MenuView = 'home' | 'expedition' | 'company' | 'loadout' | 'account' | 'how';
type AuthForm = 'signin' | 'register' | 'recover';

// kept outside showMenu so a redraw (picking a pilot) stays on the same page
let menuView: MenuView = 'home';
let authForm: AuthForm = 'signin';
// so buying again does not mean finding the same button again
let lastBuy = '';

const whole = (n: number): string => Math.floor(n).toLocaleString('en-US');
const tally = (rows: [string, string][]): string =>
  `<dl class="tally">${rows.map(([name, value]) => `<dt>${escapeHtml(name)}</dt><dd>${escapeHtml(value)}</dd>`).join('')}</dl>`;

const PILOT_SPRITE_ROWS = [
  '....OOOO....',
  '...OHHHHO...',
  '..OHHHHHHO..',
  '..OHSSSSHO..',
  '..OSSVVSSO..',
  '..OSSSSSSO..',
  '...OSSSO...',
  '..OOTTTTOO..',
  '.OOTTTTTTOO.',
  '.OOTATATTOO.',
  '..OOTTTTOO..',
  '..OOOTTOOO..',
  '....O..O....',
  '...OO..OO...',
  '...O....O...',
  '...OO..OO...',
];
const PILOT_PALETTES: Record<PilotId, Record<string, string>> = {
  prospector: { O: '#10151d', H: '#c97538', S: '#f0bc86', V: '#314b66', T: '#347c78', A: '#e9bd53' },
  vanguard: { O: '#10151d', H: '#50545c', S: '#dca978', V: '#d6a542', T: '#65727d', A: '#bb493a' },
  scout: { O: '#10151d', H: '#8c4fa8', S: '#e9b88c', V: '#58d6d3', T: '#4368a5', A: '#67d4be' },
};

function pilotPortrait(pilotId: PilotId): string {
  const palette = PILOT_PALETTES[pilotId];
  const pixels = PILOT_SPRITE_ROWS.flatMap((row, y) =>
    [...row].flatMap((pixel, x) =>
      pixel === '.'
        ? []
        : [`<rect x="${x + Math.floor((12 - row.length) / 2)}" y="${y}" width="1" height="1" fill="${palette[pixel]}"/>`],
    ),
  ).join('');
  return `<svg class="pilot-portrait" viewBox="0 0 12 16" shape-rendering="crispEdges" aria-hidden="true">${pixels}</svg>`;
}

function pilotTraits(pilotId: PilotId): string {
  const pilot = PILOTS.find((candidate) => candidate.id === pilotId) ?? PILOTS[0];
  const traits: string[] = [];
  if (pilot.hullBonus > 0) traits.push(`+${pilot.hullBonus} max hull`);
  if (pilot.thrustBonus > 0) traits.push(`+${pilot.thrustBonus} acceleration · +${Math.round(pilot.thrustBonus * 0.1)} speed`);
  if (pilot.saleBonus > 0) traits.push(`+${Math.round(pilot.saleBonus * 100)}% sale value`);
  return traits.length ? traits.join(' · ') : 'Balanced specialist · no stat penalties';
}

function expeditionPage(save: SaveData): string {
  const { run, company } = save;
  const perks = run ? PERKS.filter((perk) => run.perks.includes(perk.id)) : [];
  const state = run
    ? tally([
        ['Depth', String(run.depth + 1)],
        ['Credits', money(run.money)],
        ['Claims if you extract now', whole(claimsFor(run, 'extract'))],
      ]) +
      (perks.length
        ? `<div class="sub-h">Perks held</div><ul class="how">${perks.map((perk) => `<li><b>${escapeHtml(perk.name)}</b> - ${escapeHtml(perk.desc)}</li>`).join('')}</ul>`
        : '')
    : tally([
        ['Deepest depth cleared', String(company.stats.bestDepth)],
        ['Claims', whole(company.claims)],
      ]);
  return `<p class="menu-note">Each depth is deeper and richer. Clear it, pick a perk, then push on or extract. Lose the ship and you bank only 40%. Your campaign is not touched.</p>
    ${state}
    <button type="button" class="primary wide" data-expedition>${run ? 'Resume expedition' : 'Start expedition'}</button>`;
}

function companyPage(company: CompanyState, away: number): string {
  const upgrades = COMPANY_UPGRADES.map((upgrade) => {
    const level = company.upgrades[upgrade.id];
    const cost = companyCost(upgrade.id, level);
    return `<li class="ware">${art(shopArt(`co_${upgrade.id}`))}
      <div><h3>${escapeHtml(upgrade.name)} <small>level ${level}</small></h3><p>${escapeHtml(upgrade.desc)}</p></div>
      <button type="button" data-buy="${escapeHtml(upgrade.id)}" aria-label="Buy ${escapeHtml(upgrade.name)} for ${cost} Claims" ${company.claims >= cost ? '' : 'disabled'}><b>${whole(cost)}</b> Claims</button></li>`;
  }).join('');
  const { stats } = company;
  const records = tally([
    ['Expeditions flown', whole(stats.runs)],
    ['Brought home', whole(stats.extracts)],
    ['Deepest depth cleared', whole(stats.bestDepth)],
    ['Longest streak', whole(stats.bestStreak)],
  ]);
  const milestones = tally(
    MILESTONES.map((m) => {
      const done = company.milestones.includes(m.id);
      const at = `${whole(Math.min(stats[m.stat], m.target))}/${m.target}`;
      return [done ? m.name : `${m.name} (${at})`, done ? 'Done' : `+${m.reward}`];
    }),
  );
  return `${away > 0 ? `<p class="menu-note" role="status">While you were gone, your outposts earned <b>${whole(away)} Claims</b>.</p>` : ''}
    <p class="claims">${whole(company.claims)} Claims</p>
    <ul class="wares">${upgrades}</ul>
    <div class="sub-h">Milestones, paid when a run ends</div>${milestones}
    <div class="sub-h">Records</div>${records}`;
}

function menuPage(view: MenuView, title: string, body: string): string {
  return `<section data-view="${view}" hidden>
    <header class="menu-head"><button type="button" data-open="home">Back</button><h2>${escapeHtml(title)}</h2></header>
    ${body}
  </section>`;
}

export function showMenu(save: SaveData | null, account: Account | null, actions: MenuActions, notice = '', away = 0): void {
  const scrolled = document.querySelector('.menu-body')?.scrollTop ?? 0;
  closeOverlay();
  const expeditions = save !== null && expeditionsUnlocked(save);
  if (!expeditions && (menuView === 'expedition' || menuView === 'company')) menuView = 'home';
  const o = document.createElement('div');
  o.className = 'menu';
  const upgrades = save ? Object.values(save.levels).reduce((a, b) => a + b, 0) : 0;
  const info = save
    ? `<p class="save">Sector ${save.sector + 1}, ${escapeHtml(SECTORS[save.sector].name)}<br>${money(save.money)} · ${upgrades} upgrades</p>`
    : '';
  const legalLinks = `<a href="./terms.html" target="_blank" rel="noopener">Read the Terms of Service</a> <a href="./privacy.html" target="_blank" rel="noopener">Read the Privacy Policy</a>`;
  const passwordInput = (form: string, name: string, label: string, autocomplete: 'current-password' | 'new-password', hint = ''): string => {
    const id = `${form}-${name}`;
    const hintId = `${id}-hint`;
    return `<label for="${id}">${label}</label>
      <span class="pw-field">
        <input id="${id}" name="${name}" type="password" maxlength="128" ${autocomplete === 'new-password' ? 'minlength="15"' : ''}
          autocomplete="${autocomplete}" autocapitalize="off" spellcheck="false" required ${hint ? `aria-describedby="${hintId}"` : ''}>
        <button type="button" data-toggle-password aria-controls="${id}" aria-pressed="false">Show</button>
      </span>
      ${hint ? `<small class="field-hint" id="${hintId}">${hint}</small>` : ''}`;
  };
  const newPasswordHint = 'At least 15 characters. A short sentence works well. Common or leaked passwords are refused.';
  const googleSignInOption = (form: 'signin' | 'register'): string => `<div class="google-signin-option">
    <button class="google-signin" type="button" disabled aria-describedby="${form}-google-signin-note">
      <span class="google-mark" aria-hidden="true">G</span>
      <span>Continue with Google</span>
      <span class="google-coming-soon">Coming soon</span>
    </button>
    <p class="google-signin-note" id="${form}-google-signin-note">Google sign-in isn't available yet. Use your username and password below.</p>
  </div>
  <div class="account-divider" aria-hidden="true"><span>or use your account</span></div>`;
  const forced = account !== null && actions.passwordChangeRequired;
  if (forced) menuView = 'account';
  const accountPanel = account
    ? `<div class="account-panel account-panel-signed">
        <p class="account-who"><b>Signed in:</b> ${escapeHtml(account.username)}</p>
        ${forced ? '<p class="account-warning" role="alert">Choose a new password to keep using this account online. Your campaign still plays offline.</p>' : ''}
        <form class="account-subform" id="password-form">
          <h3>Change password</h3>
          ${passwordInput('change', 'currentPassword', 'Current password', 'current-password')}
          ${passwordInput('change', 'newPassword', 'New password', 'new-password', newPasswordHint)}
          <button type="submit" class="primary">Update password</button>
          <p class="account-status" role="status"></p>
        </form>
        ${forced ? '' : `<div class="account-actions">
          <button type="button" data-account="logout">Sign out</button>
          <button type="button" data-account="logout-all">Sign out everywhere</button>
        </div>
        <form class="account-subform" id="recovery-code-form">
          <h3>New recovery code</h3>
          <p class="field-hint">Replaces your old code. You need it to reset a forgotten password.</p>
          ${passwordInput('code', 'password', 'Password', 'current-password')}
          <button type="submit">Get a new code</button>
        </form>
        <form class="account-subform account-danger" id="delete-account-form">
          <h3>Delete account</h3>
          <p class="field-hint">Permanently deletes your account and cloud save, and removes the save kept in this browser. This cannot be undone.</p>
          ${passwordInput('delete', 'password', 'Password', 'current-password')}
          <label for="delete-confirm">Type DELETE to confirm</label>
          <input id="delete-confirm" name="confirm" autocomplete="off" autocapitalize="characters" spellcheck="false" required>
          <button type="submit" class="danger">Delete account permanently</button>
        </form>`}
        ${forced ? `<div class="account-actions"><button type="button" data-account="logout">Sign out</button></div>` : ''}
        <p class="account-status" role="status"></p>
      </div>`
    : `<form class="account-panel account-panel-auth${authForm === 'signin' ? '' : ' hidden'}" id="signin-form">
        <h3>Welcome back</h3>
        <p class="account-intro">Sign in to sync your cloud save across devices.</p>
        ${googleSignInOption('signin')}
        <label for="signin-username">Username</label>
        <input id="signin-username" name="username" minlength="3" maxlength="24" autocomplete="username" autocapitalize="off" spellcheck="false" required>
        ${passwordInput('signin', 'password', 'Password', 'current-password')}
        <button type="submit" class="primary">Sign in</button>
        <div class="account-actions">
          <button type="button" data-auth-form="register">Create an account</button>
          <button type="button" data-auth-form="recover">Forgot password?</button>
        </div>
        <p class="account-status" role="status"></p>
      </form>
      <form class="account-panel account-panel-auth${authForm === 'register' ? '' : ' hidden'}" id="register-form">
        <h3>Create your account</h3>
        <p class="account-intro">Save your progress online and pick up on another device.</p>
        ${googleSignInOption('register')}
        <label for="register-username">Username</label>
        <input id="register-username" name="username" minlength="3" maxlength="24" pattern="[A-Za-z0-9_]{3,24}" autocomplete="username" autocapitalize="off" spellcheck="false" required aria-describedby="register-username-hint">
        <small class="field-hint" id="register-username-hint">3 to 24 letters, digits or underscores.</small>
        ${passwordInput('register', 'password', 'Password', 'new-password', newPasswordHint)}
        <label class="check account-accept"><input name="accepted" type="checkbox" required aria-describedby="register-legal"> <span>I agree to the Terms of Service and Privacy Policy, and I am 13 or older.</span></label>
        <p class="menu-legal" id="register-legal">${legalLinks}</p>
        <button type="submit" class="primary">Create account</button>
        <div class="account-actions"><button type="button" data-auth-form="signin">I already have an account</button></div>
        <p class="account-status" role="status"></p>
      </form>
      <form class="account-panel account-panel-auth${authForm === 'recover' ? '' : ' hidden'}" id="recover-form">
        <h3>Reset password</h3>
        <p class="field-hint">Use the recovery code you saved when you created the account. There is no email reset.</p>
        <label for="recover-username">Username</label>
        <input id="recover-username" name="username" minlength="3" maxlength="24" autocomplete="username" autocapitalize="off" spellcheck="false" required>
        <label for="recover-code">Recovery code</label>
        <input id="recover-code" name="recoveryCode" maxlength="128" autocomplete="off" autocapitalize="off" spellcheck="false" required>
        ${passwordInput('recover', 'newPassword', 'New password', 'new-password', newPasswordHint)}
        <button type="submit" class="primary">Reset password</button>
        <div class="account-actions"><button type="button" data-auth-form="signin">Back to sign in</button></div>
        <p class="account-status" role="status"></p>
      </form>`;
  const skinOptions = save
    ? SHIP_SKINS.filter((skin) => save.unlockedSkins.includes(skin.id))
        .map((skin) => `<option value="${escapeHtml(skin.id)}" ${save.selectedSkin === skin.id ? 'selected' : ''}>${escapeHtml(skin.name)}</option>`)
        .join('')
    : '<option value="industrial">Industrial</option>';
  const weaponOptions = WEAPONS.map((weapon) =>
    `<option value="${escapeHtml(weapon.id)}" ${save?.selectedWeapon === weapon.id ? 'selected' : ''}>${escapeHtml(weapon.name)} - ${escapeHtml(weapon.description)}</option>`,
  ).join('');
  const loadoutSave = save ?? newSave();
  const pilot = PILOTS.find((candidate) => candidate.id === loadoutSave.selectedPilot) ?? PILOTS[0];
  const stats = statsFor(loadoutSave.levels, pilot.id);
  const statRows: { label: string; value: number; max: number; display: string; unit: string }[] = [
    { label: 'Hull', value: stats.hullMax, max: 300, display: whole(stats.hullMax), unit: 'HP' },
    { label: 'Blaster damage', value: stats.damage, max: 35, display: whole(stats.damage), unit: 'DMG' },
    { label: 'Fire rate', value: 1000 / stats.fireDelay, max: 5, display: (1000 / stats.fireDelay).toFixed(1), unit: 'SHOTS/S' },
    { label: 'Top speed', value: stats.maxSpeed, max: 550, display: whole(stats.maxSpeed), unit: 'SPD' },
    { label: 'Acceleration', value: stats.accel, max: 1000, display: whole(stats.accel), unit: 'ACC' },
    { label: 'Cargo', value: stats.cargoMax, max: 144, display: whole(stats.cargoMax), unit: 'ORE' },
    { label: 'Fuel', value: stats.fuelMax, max: 300, display: whole(stats.fuelMax), unit: 'MAX' },
    { label: 'Shields', value: stats.shieldMax, max: 100, display: whole(stats.shieldMax), unit: 'HP' },
  ];
  const statPanel = statRows
    .map(({ label, value, max, display, unit }) => {
      const percent = Math.max(0, Math.min(100, (value / max) * 100));
      return `<div class="pilot-stat">
        <div class="pilot-stat-heading"><span>${label}</span><span class="pilot-stat-value">${display}<small>${unit}</small></span></div>
        <div class="pilot-stat-track" role="progressbar" aria-label="${label}" aria-valuenow="${Math.round(value)}" aria-valuemin="0" aria-valuemax="${max}">
          <i style="width:${percent.toFixed(1)}%"></i>
        </div>
      </div>`;
    })
    .join('');
  const pilotCards = PILOTS.map((candidate) => {
    const unlocked = save?.unlockedPilots.includes(candidate.id) ?? false;
    const selected = candidate.id === pilot.id;
    const unlockAt = candidate.id === 'vanguard' ? 8000 : candidate.id === 'scout' ? 22000 : 0;
    const status = !save
      ? 'Campaign required'
      : unlocked
        ? pilotTraits(candidate.id)
        : `LOCKED · ${whole(unlockAt)} lifetime credits`;
    return `<button type="button" class="pilot-card" data-pilot="${candidate.id}" aria-pressed="${selected}" ${unlocked && save ? '' : 'disabled'}>
      ${pilotPortrait(candidate.id)}
      <span class="pilot-card-copy"><b>${escapeHtml(candidate.name)}</b><small>${escapeHtml(candidate.description)}</small><small class="pilot-card-status">${selected ? 'EQUIPPED · ' : ''}${escapeHtml(status)}</small></span>
    </button>`;
  }).join('');
  const loadout = `${save ? '' : '<p class="menu-note">Start a campaign to change your loadout.</p>'}
    <div class="loadout-screen">
      <div class="pilot-roster" role="group" aria-label="Choose a pilot">${pilotCards}</div>
      <section class="pilot-stats" aria-label="Pilot statistics">
        <div class="pilot-stats-title"><b>COMBAT & FLIGHT</b><span>${escapeHtml(pilot.name.toUpperCase())} · CURRENT BUILD</span></div>
        <div class="pilot-stat-grid">${statPanel}</div>
        <p class="pilot-trait"><b>PILOT TRAIT</b> ${escapeHtml(pilotTraits(pilot.id))}</p>
      </section>
      <div class="loadout loadout-controls">
        <label>Ship skin <select id="skin-select">${skinOptions}</select></label>
        <label>Weapon <select id="weapon-select">${weaponOptions}</select></label>
      </div>
    </div>`;
  const how = `<ul class="how">
    <li>Move with movement keys; aim with mouse/touch or the aim-left/aim-right bindings; fire with your fire key</li>
    <li>The campaign gives you ${CAMPAIGN_SHIPS} ships. Lose them all before beating the Dreadnought and it is game over</li>
    <li>Campaign sectors require both the quota and the displayed mission objective to open the next gate</li>
    <li><b>E</b> dock at the station to sell, repair and upgrade</li>
    <li><b>Q</b> pulse clears enemy shots and shoves rocks, then recharges</li>
    <li>Break rocks in quick succession to build a streak that drops extra ore</li>
    <li>Expeditions open after sector 2. Claims from them buy permanent Company upgrades</li>
    <li>Play the mining campaign against AI, offline or signed in to sync your save</li>
  </ul>`;
  o.innerHTML = `
    <div class="win menu-body">
      <div class="wb">
        <section data-view="home">
          <h1>ASTEROID BREAKER</h1>
          ${save ? '' : '<p class="sub">Mine the belt. Build your ship. Explore the sectors.</p>'}
          <div class="menu-play"></div>
          ${info}
          ${save && !expeditions ? '<p class="save">Expeditions open after sector 2.</p>' : ''}
          ${away > 0 ? `<p class="save" role="status">Outposts earned ${whole(away)} Claims.</p>` : ''}
          <p class="menu-status" role="status"></p>
          <nav class="menu-nav" aria-label="Menu"></nav>
          <p class="menu-legal">
            <a href="./privacy.html" target="_blank" rel="noopener">Privacy</a>
            <a href="./terms.html" target="_blank" rel="noopener">Terms</a>
            <a href="./THIRD-PARTY-NOTICES.txt" target="_blank" rel="noopener">Licences</a>
          </p>
        </section>
        ${save && expeditions ? menuPage('expedition', 'Expedition', expeditionPage(save)) : ''}
        ${save && expeditions ? menuPage('company', 'Company', companyPage(save.company, away)) : ''}
        ${menuPage('loadout', 'Loadout', loadout)}
        ${menuPage('account', 'Account', accountPanel)}
        ${menuPage('how', 'How to play', how)}
      </div>
    </div>`;

  const showView = (view: MenuView): void => {
    menuView = view;
    o.querySelectorAll<HTMLElement>('section[data-view]').forEach((section) => {
      section.hidden = section.dataset.view !== view;
    });
  };
  const focusView = (from: MenuView = 'home'): void => {
    const find = (selector: string): HTMLElement | null => o.querySelector<HTMLElement>(selector);
    const page = `section[data-view="${menuView}"]`;
    const target =
      menuView === 'home'
        ? find(`.menu-nav [data-open="${from}"]`) ?? find('.menu-play button')
        : find(`${page} [data-buy="${lastBuy}"]:not(:disabled)`) ??
          find(`${page} form:not(.hidden) input`) ??
          find(`${page} button.primary`) ??
          find(`${page} button`);
    target?.focus();
  };
  const open = (view: MenuView): void => {
    const from = menuView;
    lastBuy = '';
    showView(view);
    const body = o.querySelector('.menu-body');
    if (body) body.scrollTop = 0;
    focusView(from);
  };

  const button = (parent: string, label: string, onClick: () => void): HTMLButtonElement => {
    const element = document.createElement('button');
    element.type = 'button';
    element.textContent = label;
    element.addEventListener('click', onClick);
    o.querySelector(parent)?.appendChild(element);
    return element;
  };
  const link = (label: string, view: MenuView): void => {
    button('.menu-nav', label, () => open(view)).dataset.open = view;
  };

  button('.menu-play', !save ? 'Play against AI' : campaignOver(save) ? 'Start a new campaign' : 'Continue campaign', actions.playAi).className = 'primary';
  if (save && expeditions) {
    button('.menu-play', save.run ? `Resume expedition (depth ${save.run.depth + 1})` : 'Expedition', () => open('expedition')).dataset.open =
      'expedition';
  }

  if (expeditions) link('Company', 'company');
  link('Loadout', 'loadout');
  link(account ? 'Account' : 'Sign in / Account', 'account');
  button('.menu-nav', 'Settings', () =>
    showSettings(() => {
      showMenu(save, account, actions, notice, away);
      // the menu is drawn again, so focus goes back to the button that opened the dialog
      document.querySelector<HTMLElement>('.menu-nav [data-settings]')?.focus();
    }),
  ).dataset.settings = '';
  link('How to play', 'how');
  if (save) {
    button('.menu-nav', 'New campaign', () => {
      if (window.confirm('Start over? Your current campaign save will be replaced.')) actions.newGame();
    });
  }

  o.querySelectorAll<HTMLButtonElement>('.menu-head [data-open]').forEach((back) => {
    back.addEventListener('click', () => open('home'));
  });
  o.addEventListener('keydown', (event) => {
    if (event.key === 'Escape' && menuView !== 'home') open('home');
  });

  o.querySelectorAll<HTMLButtonElement>('[data-pilot]').forEach((button) => {
    button.addEventListener('click', () => {
      const pilotId = button.dataset.pilot;
      if (pilotId) actions.selectPilot(pilotId as PilotId);
    });
  });
  const skin = o.querySelector('#skin-select') as HTMLSelectElement;
  skin.disabled = !save;
  skin.addEventListener('change', () => actions.selectSkin(skin.value as ShipSkinId));
  const weapon = o.querySelector('#weapon-select') as HTMLSelectElement;
  weapon.disabled = !save;
  weapon.addEventListener('change', () => actions.selectWeapon(weapon.value as WeaponId));
  o.querySelector('[data-expedition]')?.addEventListener('click', actions.expedition);
  o.querySelectorAll<HTMLButtonElement>('[data-buy]').forEach((node) => {
    node.addEventListener('click', () => {
      lastBuy = node.dataset.buy ?? '';
      actions.buyCompany(lastBuy as CompanyUpgradeId);
    });
  });
  // a form stays disabled while its request runs, so a second click cannot submit it twice
  const run = (form: HTMLElement, task: () => Promise<unknown>): void => {
    const fields = Array.from(form.querySelectorAll<HTMLInputElement | HTMLButtonElement>('input,button'));
    if (fields.some((field) => field.disabled)) return;
    for (const field of fields) field.disabled = true;
    form.setAttribute('aria-busy', 'true');
    void task()
      .catch((error: unknown) => setAccountStatus(o, error))
      .finally(() => {
        for (const field of fields) field.disabled = false;
        form.removeAttribute('aria-busy');
      });
  };
  const field = (form: HTMLFormElement, name: string): string => String(new FormData(form).get(name) ?? '');
  const showRecoveryCode = (code: string, intro: string): void => {
    showOverlay(
      'SAVE YOUR RECOVERY CODE',
      `${escapeHtml(intro)} This code is the only way to reset a forgotten password. It is shown once and there is no email reset, so store it somewhere safe now.`,
      [{ label: 'I have saved it', primary: true, onClick: actions.refresh }],
      `<div class="recovery-code"><textarea readonly rows="2" aria-label="Recovery code" spellcheck="false">${escapeHtml(code)}</textarea><button type="button" data-copy-code>Copy</button></div>
      <p class="recovery-copy-status" role="status"></p>`,
    );
    const box = overlayEl;
    const input = box?.querySelector<HTMLTextAreaElement>('.recovery-code textarea');
    const status = box?.querySelector<HTMLElement>('.recovery-copy-status');
    const copyByHand = (): void => {
      input?.select();
      if (status) status.textContent = 'Press Ctrl+C (or Cmd+C) to copy the selected code.';
    };
    box?.querySelector('[data-copy-code]')?.addEventListener('click', () => {
      if (!navigator.clipboard) {
        copyByHand();
        return;
      }
      navigator.clipboard.writeText(code).then(
        () => {
          if (status) status.textContent = 'Copied to the clipboard.';
        },
        copyByHand,
      );
    });
  };
  o.querySelectorAll<HTMLButtonElement>('[data-toggle-password]').forEach((toggle) => {
    toggle.setAttribute('aria-label', 'Show password');
    toggle.addEventListener('click', () => {
      const input = o.querySelector<HTMLInputElement>(`#${toggle.getAttribute('aria-controls') ?? ''}`);
      if (!input) return;
      const show = input.type === 'password';
      input.type = show ? 'text' : 'password';
      toggle.textContent = show ? 'Hide' : 'Show';
      toggle.setAttribute('aria-pressed', String(show));
      toggle.setAttribute('aria-label', show ? 'Hide password' : 'Show password');
    });
  });
  o.querySelectorAll<HTMLButtonElement>('[data-auth-form]').forEach((switcher) => {
    switcher.addEventListener('click', () => {
      authForm = switcher.dataset.authForm as AuthForm;
      for (const [name, id] of [['signin', 'signin-form'], ['register', 'register-form'], ['recover', 'recover-form']] as const) {
        o.querySelector(`#${id}`)?.classList.toggle('hidden', name !== authForm);
      }
      o.querySelector<HTMLElement>(`#${authForm}-form input`)?.focus();
    });
  });
  o.querySelectorAll<HTMLButtonElement>('[data-account="logout"]').forEach((button) => {
    button.addEventListener('click', () => run(button.parentElement as HTMLElement, actions.signOut));
  });
  o.querySelector<HTMLButtonElement>('[data-account="logout-all"]')?.addEventListener('click', (event) => {
    run((event.currentTarget as HTMLElement).parentElement as HTMLElement, actions.signOutEverywhere);
  });
  const passwordForm = o.querySelector<HTMLFormElement>('#password-form');
  passwordForm?.addEventListener('submit', (event) => {
    event.preventDefault();
    const currentPassword = field(passwordForm, 'currentPassword');
    const newPassword = field(passwordForm, 'newPassword');
    const problem = newPasswordProblem(newPassword);
    if (problem) return setAccountStatus(o, problem);
    run(passwordForm, () => actions.changePassword(currentPassword, newPassword));
  });
  const recoveryCodeForm = o.querySelector<HTMLFormElement>('#recovery-code-form');
  recoveryCodeForm?.addEventListener('submit', (event) => {
    event.preventDefault();
    const password = field(recoveryCodeForm, 'password');
    run(recoveryCodeForm, async () => {
      const code = await actions.rotateRecoveryCode(password);
      showRecoveryCode(code, 'Your old recovery code no longer works.');
    });
  });
  const deleteForm = o.querySelector<HTMLFormElement>('#delete-account-form');
  deleteForm?.addEventListener('submit', (event) => {
    event.preventDefault();
    const password = field(deleteForm, 'password');
    if (field(deleteForm, 'confirm').trim() !== 'DELETE') return setAccountStatus(o, 'Type DELETE in capitals to confirm.');
    run(deleteForm, () => actions.deleteAccount(password));
  });

  const signinForm = o.querySelector<HTMLFormElement>('#signin-form');
  signinForm?.addEventListener('submit', (event) => {
    event.preventDefault();
    const username = field(signinForm, 'username').trim();
    const password = field(signinForm, 'password');
    // a successful sign-in redraws the menu, which should land on the home page
    menuView = 'home';
    run(signinForm, async () => {
      try {
        await actions.authenticate(username, password, false, false);
      } catch (error) {
        menuView = 'account';
        throw error;
      }
    });
  });
  const registerForm = o.querySelector<HTMLFormElement>('#register-form');
  registerForm?.addEventListener('submit', (event) => {
    event.preventDefault();
    const username = field(registerForm, 'username').trim();
    const password = field(registerForm, 'password');
    const problem = newPasswordProblem(password);
    if (problem) return setAccountStatus(o, problem);
    if (field(registerForm, 'accepted') !== 'on') {
      return setAccountStatus(o, 'To create an account, agree to the Terms and Privacy Policy and confirm you are 13 or older.');
    }
    menuView = 'home';
    run(registerForm, async () => {
      try {
        const result = await actions.authenticate(username, password, true, true);
        authForm = 'signin';
        if (result.recoveryCode) showRecoveryCode(result.recoveryCode, 'Your account is ready.');
      } catch (error) {
        menuView = 'account';
        throw error;
      }
    });
  });
  const recoverForm = o.querySelector<HTMLFormElement>('#recover-form');
  recoverForm?.addEventListener('submit', (event) => {
    event.preventDefault();
    const username = field(recoverForm, 'username').trim();
    const recoveryCode = field(recoverForm, 'recoveryCode').trim();
    const newPassword = field(recoverForm, 'newPassword');
    const problem = newPasswordProblem(newPassword);
    if (problem) return setAccountStatus(o, problem);
    menuView = 'home';
    run(recoverForm, async () => {
      try {
        const result = await actions.recoverAccount(username, recoveryCode, newPassword);
        authForm = 'signin';
        showRecoveryCode(result.recoveryCode, 'Your password is reset and every other session was signed out. Your old code is used up, so here is a new one.');
      } catch (error) {
        menuView = 'account';
        throw error;
      }
    });
  });
  if (actions.retry) {
    const retry = document.createElement('button');
    retry.type = 'button';
    retry.textContent = 'Try again';
    retry.addEventListener('click', actions.retry);
    o.querySelector('.menu-status')?.after(retry);
  }
  root().appendChild(o);
  overlayEl = o;
  if (notice) {
    o.querySelectorAll('.menu-status, .account-status').forEach((status) => {
      status.textContent = notice;
    });
  }
  showView(menuView);
  focusView();
  const body = o.querySelector('.menu-body');
  if (body) body.scrollTop = scrolled;
}

function setAccountStatus(rootElement: HTMLElement, error: unknown): void {
  const message = typeof error === 'string' ? error : error instanceof Error ? error.message : 'Account request failed.';
  rootElement.querySelectorAll<HTMLElement>('.account-status').forEach((status) => {
    status.textContent = message;
  });
}

function pips(level: number, max: number): string {
  let s = '';
  for (let i = 0; i < max; i++) s += `<i class="${i < level ? 'on' : ''}"></i>`;
  return `<span class="pips">${s}</span>`;
}

type Tab = 'market' | 'upgrades' | 'contracts';
let tab: Tab = 'market';
const TABS: { id: Tab; label: string }[] = [
  { id: 'market', label: 'Market' },
  { id: 'upgrades', label: 'Upgrades' },
  { id: 'contracts', label: 'Contracts' },
];

const mmss = (s: number): string => `${Math.floor(s / 60)}:${String(s % 60).padStart(2, '0')}`;

/** Company shop art: a big picture in a dark display slot. */
const art = (svg: string): string => `<div class="art">${svg}</div>`;

function renderShop(): void {
  const api = shopApi;
  if (!api) return;
  const box = document.getElementById('shop');
  if (!box) return;
  const save = api.save;
  const cargo = api.cargo();
  const stats = api.stats();
  const hull = api.hull();
  const fuel = api.fuel();
  const clock = api.clock();
  const info = api.info();
  const sector = Math.min(info.threat, 8);
  const act = api.active();
  const offers = api.offers();

  let body: string;
  if (tab === 'market') {
    let holdValue = 0;
    const rows = ORE_IDS.map((o) => {
      const p = api.market.prices[o];
      holdValue += p * cargo[o];
      const ch = ((p - api.market.prev[o]) / api.market.prev[o]) * 100;
      const cls = ch > 0.4 ? 'up' : ch < -0.4 ? 'down' : '';
      const ev = api.market.events.find((e) => e.ore === o);
      return `<tr>
        <td>${oreIcon(o, 'oi sw')}${escapeHtml(ORES[o].name)}${ev ? `<small class="evtag">${escapeHtml(ev.label.split(':')[0])}</small>` : ''}</td>
        <td class="num">${money(p)}</td>
        <td class="num"><em class="${cls}">${ch > 0.4 ? '+' : ''}${ch.toFixed(0)}%</em></td>
        <td class="num">${cargo[o]}</td>
        <td class="num">${money(p * cargo[o])}</td>
        <td class="r"><button data-act="sell" data-id="${escapeHtml(o)}" aria-label="Sell ${escapeHtml(ORES[o].name)}" ${cargo[o] ? '' : 'disabled'}>Sell</button></td>
      </tr>`;
    }).join('');
    const hullMissing = Math.ceil(stats.hullMax - hull);
    const fuelMissing = Math.ceil(stats.fuelMax - fuel);
    const rc = repairCost(hullMissing, sector);
    const fc = refuelCost(fuelMissing, sector);
    body = `
      <div class="sub-h">Ore buyers</div>
      <table class="grid">
        <thead><tr><th>Ore</th><th class="num">Price</th><th class="num">Trend</th><th class="num">Hold</th><th class="num">Value</th><th></th></tr></thead>
        <tbody>${rows}</tbody>
        <tfoot><tr><td colspan="4">Total cargo value</td><td class="num">${money(holdValue)}</td><td class="r"><button class="primary" data-act="sellall" ${cargoTotal(cargo) ? '' : 'disabled'}>Sell all</button></td></tr></tfoot>
      </table>
      <div class="sub-h">Ship service</div>
      <table class="grid">
        <thead><tr><th>System</th><th class="num">Level</th><th class="num">Cost</th><th></th></tr></thead>
        <tbody>
          <tr><td>Hull</td><td class="num">${Math.ceil(hull)} / ${stats.hullMax}</td><td class="num">${hullMissing > 0 ? money(rc) : '-'}</td><td class="r"><button data-act="repair" ${hullMissing > 0 && save.money >= 1 ? '' : 'disabled'}>Repair</button></td></tr>
          <tr><td>Fuel</td><td class="num">${Math.ceil(fuel)} / ${stats.fuelMax}</td><td class="num">${fuelMissing > 0 ? money(fc) : '-'}</td><td class="r"><button data-act="refuel" ${fuelMissing > 0 && save.money >= 1 ? '' : 'disabled'}>Refuel</button></td></tr>
        </tbody>
        <tfoot><tr><td colspan="2">Full service</td><td class="num">${money(rc + fc)}</td><td class="r"><button data-act="service" ${hullMissing + fuelMissing > 0 ? '' : 'disabled'}>Do both</button></td></tr></tfoot>
      </table>`;
  } else if (tab === 'upgrades') {
    const rows = UPGRADES.map((u) => {
      const lvl = save.levels[u.id];
      const maxed = lvl >= u.max;
      const cost = maxed ? 0 : upgradeCost(u.id, lvl);
      return `<tr>
        <td><b>${escapeHtml(u.name)}</b></td>
        <td class="desc">${escapeHtml(u.desc)}</td>
        <td>${pips(lvl, u.max)}</td>
        <td class="num">${maxed ? '-' : money(cost)}</td>
        <td class="r"><button data-act="buy" data-id="${escapeHtml(u.id)}" aria-label="${maxed ? 'Maxed' : 'Buy'} ${escapeHtml(u.name)}" ${maxed || !canBuyUpgrade(save, u.id) ? 'disabled' : ''}>${maxed ? 'Maxed' : 'Buy'}</button></td>
      </tr>`;
    }).join('');
    body = `<table class="grid">
      <thead><tr><th>Equipment</th><th>Effect</th><th>Level</th><th class="num">Cost</th><th></th></tr></thead>
      <tbody>${rows}</tbody></table>`;
  } else {
    const row = (c: Contract, mode: 'active' | 'offer'): string => {
      const left = Math.max(0, Math.round(c.deadline - clock));
      const have = cargo[c.ore];
      const btn =
        mode === 'offer'
          ? `<button data-act="accept" data-id="${c.id}" aria-label="Accept ${c.qty} ${escapeHtml(ORES[c.ore].name)}" ${act.length >= 2 ? 'disabled' : ''}>Accept</button>`
          : have >= c.qty
            ? `<button class="primary" data-act="deliver">Deliver</button>`
            : `<span class="dim">${have} / ${c.qty} held</span>`;
      return `<tr>
        <td>${oreIcon(c.ore, 'oi sw')}${escapeHtml(ORES[c.ore].name)}</td>
        <td class="num">${c.qty}</td>
        <td class="num">${mmss(left)}</td>
        <td class="num">${money(c.reward)}</td>
        <td class="r">${btn}</td>
      </tr>`;
    };
    const head = '<thead><tr><th>Ore</th><th class="num">Qty</th><th class="num">Time</th><th class="num">Pays</th><th></th></tr></thead>';
    body = `
      <div class="sub-h">Accepted (${act.length} / 2)</div>
      <table class="grid">${head}<tbody>${act.map((c) => row(c, 'active')).join('') || '<tr><td colspan="5" class="empty">No accepted contracts.</td></tr>'}</tbody></table>
      <div class="sub-h">Available <button class="mini" data-act="refresh">Reroll</button></div>
      <table class="grid">${head}<tbody>${offers.map((c) => row(c, 'offer')).join('') || '<tr><td colspan="5" class="empty">No offers right now.</td></tr>'}</tbody></table>
      <p class="note">Contracts are filled automatically when you dock with enough ore. Late contracts pay nothing.</p>`;
  }

  const { mission } = info;
  const pct = Math.min(100, (info.earned / info.goal) * 100);
  const gate = api.gateReady()
    ? 'Warp gate open'
    : info.bossName
      ? `Meet quota and mission, then defeat the ${info.bossName}`
      : info.earned < info.goal
        ? `Quota: ${money(info.goal - info.earned)} more`
        : `Mission: ${mission.description} (${mission.progress}/${mission.target})`;
  const html = `
    <div class="wt"><span>HOME STATION - ${escapeHtml(info.name.toUpperCase())}</span><button class="x" data-act="launch" title="Launch (E)" aria-label="Launch">X</button></div>
    <div class="wb">
      <div class="shop-top">
        <div class="tabs">${TABS.map((t) => `<button class="tab ${t.id === tab ? 'on' : ''}" data-act="tab" data-id="${escapeHtml(t.id)}" aria-pressed="${t.id === tab}">${escapeHtml(t.label)}</button>`).join('')}</div>
        <div class="funds"><label>CASH</label><b class="lcd">${money(save.money)}</b></div>
      </div>
      <div class="tabbody">${body}</div>
      <div class="statusbar">
        <div class="quota"><span>${escapeHtml(info.quotaLabel)}</span><div class="track goal"><i style="width:${pct}%"></i></div><span>${money(info.earned)} / ${money(info.goal)}</span><span class="gate">${mission.complete ? 'Mission complete - ' : ''}${escapeHtml(gate)}</span></div>
        <button class="primary" data-act="launch">Launch (E)</button>
      </div>
    </div>`;
  // redrawn every second: replacing identical markup would still drop scroll and focus
  if (box.firstElementChild && html === shopHtml) return;
  // the list scrolls on a tall screen, the whole body on a short one
  const same = shopTab === tab;
  const scroll = same ? (box.querySelector('.tabbody')?.scrollTop ?? 0) : 0;
  const outer = box.querySelector('.wb')?.scrollTop ?? 0;
  const focused = box.contains(document.activeElement) ? (document.activeElement as HTMLElement) : null;
  const focusKey = focused?.dataset.act ? `[data-act="${focused.dataset.act}"]${focused.dataset.id ? `[data-id="${focused.dataset.id}"]` : ''}` : '';
  shopHtml = html;
  shopTab = tab;
  box.innerHTML = html;
  const list = box.querySelector('.tabbody');
  if (list) list.scrollTop = scroll;
  const whole_ = box.querySelector('.wb');
  if (whole_) whole_.scrollTop = outer;
  if (focusKey) box.querySelector<HTMLElement>(focusKey)?.focus({ preventScroll: true });
}

export function openShop(api: ShopApi): void {
  closeShop();
  tab = 'market';
  shopApi = api;
  const o = document.createElement('div');
  o.className = 'overlay shop-wrap';
  o.innerHTML = '<div class="shop" id="shop" role="dialog" aria-modal="true" aria-label="Home station"></div>';
  root().appendChild(o);
  overlayEl = o;
  trapFocus(o.firstElementChild as HTMLElement);
  o.addEventListener('pointerdown', () => (pressed = true));
  window.addEventListener('pointerup', () => (pressed = false));
  o.addEventListener('click', (ev) => {
    const t = (ev.target as HTMLElement).closest('[data-act]') as HTMLElement | null;
    if (!t || !shopApi) return;
    const id = t.dataset.id ?? '';
    switch (t.dataset.act) {
      case 'sell':
        shopApi.sell(id as OreId);
        break;
      case 'sellall':
        shopApi.sell('all');
        break;
      case 'repair':
        shopApi.repair();
        break;
      case 'refuel':
        shopApi.refuel();
        break;
      case 'service':
        shopApi.service();
        break;
      case 'buy':
        shopApi.buy(id as UpgradeId);
        break;
      case 'accept':
        shopApi.accept(Number(id));
        break;
      case 'deliver':
        shopApi.deliver();
        break;
      case 'refresh':
        shopApi.refresh();
        break;
      case 'tab':
        tab = id as Tab;
        break;
      case 'launch':
        shopApi.launch();
        return;
    }
    renderShop();
  });
  renderShop();
  shopTimer = window.setInterval(() => {
    if (!pressed) renderShop();
  }, 1000);
}

export function closeShop(): void {
  window.clearInterval(shopTimer);
  shopApi = null;
  closeOverlay();
}

export function shopOpen(): boolean {
  return shopApi !== null;
}
