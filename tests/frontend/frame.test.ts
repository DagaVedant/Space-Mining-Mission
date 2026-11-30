import { describe, expect, it } from 'vitest';
import { gameAddress, isFramed, showFramedNotice } from '../../frontend/src/frame';

describe('frame guard', () => {
  it('sees a page that is not the top window as framed', () => {
    const top = {};
    expect(isFramed({ top, self: top })).toBe(false);
    expect(isFramed({ top, self: {} })).toBe(true);
  });

  it('treats a top window it cannot read as framed', () => {
    const blocked = {
      get top(): unknown {
        throw new DOMException('Blocked a frame', 'SecurityError');
      },
      self: {},
    };
    expect(isFramed(blocked)).toBe(true);
  });

  it('opens the game from its own address, without a query or fragment', () => {
    expect(gameAddress({ origin: 'https://dagavedant.github.io', pathname: '/Space-Mining-Mission/' })).toBe(
      'https://dagavedant.github.io/Space-Mining-Mission/',
    );
  });

  it('shows one plain message and a link that leaves the frame', () => {
    const made: Record<string, unknown>[] = [];
    const box = {
      hidden: true,
      classes: [] as string[],
      children: [] as unknown[],
      classList: { add: (name: string) => box.classes.push(name) },
      replaceChildren: (...nodes: unknown[]) => (box.children = nodes),
    };
    const doc = {
      getElementById: (id: string) => (id === 'startup-state' ? box : null),
      createElement: (tag: string) => {
        const node: Record<string, unknown> = { tag, focus: () => (node.focused = true) };
        made.push(node);
        return node;
      },
    } as unknown as Document;

    showFramedNotice(doc, 'https://example.test/game/');

    expect(box.hidden).toBe(false);
    expect(box.classes).toContain('framed');
    const [note, link] = box.children as Record<string, unknown>[];
    expect(note.tag).toBe('p');
    expect(String(note.textContent)).toMatch(/does not run inside another web page/);
    expect(link.tag).toBe('a');
    expect(link.href).toBe('https://example.test/game/');
    expect(link.target).toBe('_top');
    expect(link.focused).toBe(true);
    expect(made).toHaveLength(2);
  });
});
