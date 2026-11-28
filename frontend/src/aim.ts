/** Radians per second a held aim key turns the ship at sensitivity 1. */
export const KEY_AIM_SPEED = 4.4;

/** Which input aimed last: the mouse keeps aiming until an aim key is pressed, and the other way round. */
export type AimSource = 'pointer' | 'keys';

const TAU = Math.PI * 2;

/** Turns an angle for the aim-left / aim-right keys, kept within -PI..PI. */
export function turnAim(angle: number, left: boolean, right: boolean, dt: number, sensitivity: number): number {
  if (left === right) return angle;
  const turned = angle + (right ? 1 : -1) * KEY_AIM_SPEED * sensitivity * dt;
  return turned - TAU * Math.floor((turned + Math.PI) / TAU);
}
