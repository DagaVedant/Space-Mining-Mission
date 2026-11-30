import Phaser from 'phaser';
import { sfx } from '../audio';
import { AST_R, VARIANTS, buildTextures, ensureShipTextures, type Sz } from '../art';
import { ORE_IDS, SHIP_SKINS, type WeaponId } from '../data';
import { buyCompanyUpgrade, collectOutposts } from '../company';
import { campaignOver, clearSave, loadSave, newSave, persist, restartCampaign } from '../progress';
import { resetSession } from '../session';
import { applyGameSettings, closeOverlay, showMenu, type MenuActions } from '../ui';
import { loadSettings } from '../settings';
import type { VoyageMode } from '../voyage';

interface Drifter {
  img: Phaser.GameObjects.Image;
  vx: number;
  vy: number;
  spin: number;
}

export class MenuScene extends Phaser.Scene {
  private drifters: Drifter[] = [];
  private stars: Phaser.GameObjects.TileSprite[] = [];
  private scrollX = 0;
  /** outpost income banked on this visit, shown until the menu is left */
  private away = 0;
  private shipPreview!: Phaser.GameObjects.Image;

  constructor() {
    super('Menu');
  }

  preload(): void {
    for (const skin of SHIP_SKINS) {
      const key = `ship_${skin.id}`;
      if (!this.textures.exists(key)) {
        this.load.svg(key, `${import.meta.env.BASE_URL}assets/ships/${skin.id}.svg`);
      }
    }
  }

  create(): void {
    buildTextures(this);
    ensureShipTextures(this, SHIP_SKINS.map((skin) => skin.id));
    applyGameSettings(loadSettings());
    this.cameras.main.setBackgroundColor(0x07090c);
    this.cameras.main.fadeIn(400, 0, 0, 0);
    this.drifters = [];
    this.scrollX = 0;
    this.stars = ['stars1', 'stars2', 'stars3'].map((k) =>
      this.add.tileSprite(0, 0, this.scale.width, this.scale.height, k).setOrigin(0),
    );
    const fit = (): void => {
      for (const star of this.stars) star.setSize(this.scale.width, this.scale.height);
    };
    this.scale.on('resize', fit);
    this.events.once(Phaser.Scenes.Events.SHUTDOWN, () => this.scale.off('resize', fit));
    const sizes: Sz[] = ['L', 'M', 'S'];
    // a few, starting clear of the menu panel on the left
    for (let i = 0; i < 6; i++) {
      const sz = sizes[i % sizes.length];
      const ore = ORE_IDS[i % ORE_IDS.length];
      const img = this.add
        .image(620 + i * 130, 70 + ((i * 263) % 580), `ast_${ore}_${sz}_${Math.floor(Math.random() * VARIANTS)}`)
        .setScale(0.9 + AST_R[sz] / 120)
        .setAlpha(0.55);
      this.drifters.push({ img, vx: -(5 + Math.random() * 7), vy: (Math.random() - 0.5) * 3, spin: (Math.random() - 0.5) * 8 });
    }
    this.shipPreview = this.add.image(980, 470, 'ship_industrial').setScale(2.2).setRotation(-0.3);
    this.tweens.add({ targets: this.shipPreview, y: 490, duration: 2600, yoyo: true, repeat: -1, ease: 'Sine.easeInOut' });

    this.away = 0;
    const local = loadSave();
    this.collectAway(local);
    this.showHome(local);
    this.events.once(Phaser.Scenes.Events.SHUTDOWN, () => {
      closeOverlay();
    });
    window.dispatchEvent(new CustomEvent('rockbreaker-menu-ready'));
  }

  private collectAway(save: ReturnType<typeof newSave> | null): void {
    if (!save) return;
    const earned = collectOutposts(save.company);
    if (earned <= 0) return;
    this.away = earned;
    persist(save);
  }

  private showHome(save: ReturnType<typeof newSave> | null): void {
    this.shipPreview?.setTexture(`ship_${save?.selectedSkin ?? 'industrial'}`);
    const actions: MenuActions = {
      playAi: () => this.begin(save ?? newSave()),
      expedition: () => {
        if (save) this.begin(save, 'expedition');
      },
      newGame: () => {
        clearSave();
        const fresh = restartCampaign(save);
        persist(fresh);
        this.begin(fresh);
      },
      selectPilot: (pilot) => {
        if (!save || !save.unlockedPilots.includes(pilot)) return;
        save.selectedPilot = pilot;
        persist(save);
        this.showHome(save);
      },
      selectSkin: (skin) => {
        if (!save || !save.unlockedSkins.includes(skin)) return;
        save.selectedSkin = skin;
        persist(save);
        this.showHome(save);
      },
      selectWeapon: (weapon: WeaponId) => {
        if (!save) return;
        save.selectedWeapon = weapon;
        persist(save);
        this.showHome(save);
      },
      buyCompany: (id) => {
        if (!save || !buyCompanyUpgrade(save.company, id)) return;
        persist(save);
        this.showHome(save);
      },
    };
    showMenu(save, actions, this.away);
  }

  private begin(save: ReturnType<typeof newSave>, mode: VoyageMode = 'campaign'): void {
    sfx.init();
    if (mode === 'campaign' && campaignOver(save)) {
      save = restartCampaign(save);
      persist(save);
    }
    resetSession(save, mode);
    closeOverlay();
    this.scene.start('Play');
  }

  update(_t: number, delta: number): void {
    const dt = delta / 1000;
    this.scrollX += dt * 14;
    this.stars[0].tilePositionX = this.scrollX * 0.3;
    this.stars[1].tilePositionX = this.scrollX * 0.7;
    this.stars[2].tilePositionX = this.scrollX * 1.4;
    for (const d of this.drifters) {
      d.img.x += d.vx * dt;
      d.img.y += d.vy * dt;
      d.img.angle += d.spin * dt;
      if (d.img.x < -120) {
        d.img.x = this.scale.width + 120;
        d.img.y = Math.random() * this.scale.height;
      }
    }
  }
}
