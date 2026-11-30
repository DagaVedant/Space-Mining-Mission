import Phaser from 'phaser';
import './style.css';
import { MenuScene } from './scenes/MenuScene';
import { PlayScene } from './scenes/PlayScene';
import { PvpScene } from './scenes/PvpScene';
import { gameAddress, isFramed, showFramedNotice } from './frame';
import { installErrorScreen, showStartupError } from './status';

installErrorScreen();

/** The game draws into one canvas, which a screen reader would otherwise skip or announce as nothing. */
function nameCanvas(game: Phaser.Game): void {
  const name = (): void => {
    game.canvas.setAttribute('role', 'img');
    game.canvas.setAttribute('aria-label', 'Asteroid Breaker game view');
  };
  if (game.canvas) name();
  else game.events.once(Phaser.Core.Events.READY, name);
}

if (isFramed(window)) {
  // not started, and no saved session is read: a page that frames the game gets nothing from it
  showFramedNotice(document, gameAddress(window.location));
} else {
  try {
    const game = new Phaser.Game({
      type: Phaser.AUTO,
      parent: 'app',
      width: 1280,
      height: 720,
      backgroundColor: '#07090c',
      // fills the whole window: at least 1280x720 of view, with the longer side showing more
      scale: { mode: Phaser.Scale.EXPAND },
      physics: { default: 'arcade', arcade: { gravity: { x: 0, y: 0 } } },
      scene: [MenuScene, PlayScene, PvpScene],
      // powerPreference asks laptops with two GPUs for the faster one
      render: { pixelArt: true, antialias: false, roundPixels: true, powerPreference: 'high-performance' },
    });
    nameCanvas(game);
  } catch (error) {
    console.error('The game could not start.', error);
    showStartupError('The game could not start in this browser. Reload to try again, or try another browser.');
  }
}
