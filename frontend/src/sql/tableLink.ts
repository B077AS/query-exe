import { StateEffect, StateField, type Extension } from '@codemirror/state';
import { Decoration, EditorView, ViewPlugin, type DecorationSet } from '@codemirror/view';
import { tableAt, type CatalogTable } from './context';

// Ctrl+click (Cmd on a Mac) on a table's name or alias opens it; with the key held the name under the pointer is underlined.

const setLink = StateEffect.define<{ from: number; to: number } | null>();
const linkField = StateField.define<DecorationSet>({
  create: () => Decoration.none,
  update(value, tr) {
    // an edit moves the text under the underline: it goes
    if (tr.docChanged) value = Decoration.none;
    for (const effect of tr.effects) {
      if (effect.is(setLink)) value = effect.value ? Decoration.set([Decoration.mark({ class: 'cm-table-link' }).range(effect.value.from, effect.value.to)]) : Decoration.none;
    }
    return value;
  },
  provide: (f) => EditorView.decorations.from(f),
});

export function tableLinks(engine: () => string, catalog: () => CatalogTable[], open: (table: CatalogTable) => void): Extension {
  /** The table under the pointer; a click past the end of a line is not on the last word of it. */
  function under(view: EditorView, event: MouseEvent): ReturnType<typeof tableAt> {
    const pos = view.posAtCoords({ x: event.clientX, y: event.clientY });
    if (pos === null) return null;
    const found = tableAt(view.state.doc.toString(), pos, engine(), catalog());
    // the tree only offers properties for tables
    if (!found || found.table.view) return null;
    const start = view.coordsAtPos(found.from, 1);
    const end = view.coordsAtPos(found.to, -1);
    const on = !!start && !!end && event.clientX >= start.left && event.clientX <= end.right && event.clientY >= start.top && event.clientY <= end.bottom;
    return on ? found : null;
  }

  function show(view: EditorView, range: { from: number; to: number } | null): void {
    if (!range && view.state.field(linkField).size === 0) return;
    view.dispatch({ effects: setLink.of(range) });
  }

  // letting go of the key removes the underline even while the pointer rests
  const release = ViewPlugin.define((view) => {
    const up = (e: KeyboardEvent): void => {
      if (e.key === 'Control' || e.key === 'Meta') show(view, null);
    };
    window.addEventListener('keyup', up);
    return { destroy: () => window.removeEventListener('keyup', up) };
  });

  return [
    linkField,
    release,
    EditorView.theme({ '.cm-table-link, .cm-table-link *': { textDecoration: 'underline', textUnderlineOffset: '3px', cursor: 'pointer' } }),
    EditorView.domEventHandlers({
      mousemove(event, view) {
        show(view, event.ctrlKey || event.metaKey ? under(view, event) : null);
      },
      mouseleave(_event, view) {
        show(view, null);
      },
      mousedown(event, view) {
        if (event.button !== 0 || !(event.ctrlKey || event.metaKey) || event.shiftKey || event.altKey) return false;
        const found = under(view, event);
        if (!found) return false;
        event.preventDefault();
        show(view, null);
        open(found.table);
        return true;
      },
    }),
  ];
}
