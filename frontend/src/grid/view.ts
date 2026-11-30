import { reactive } from 'vue';
import type { GridSnapshot } from '../api';
import type { Filters } from './filter';

/** How a result is being looked at. It belongs to the result, not to the grid on screen, so switching result tabs keeps it. */
export interface GridView {
  search: string;
  filters: Filters;
  sort: { col: number; dir: 'asc' | 'desc' } | null;
  /** Printed as a command line client would, instead of the grid. */
  asText: boolean;
}

const views = new WeakMap<GridSnapshot, GridView>();

export function viewOf(grid: GridSnapshot): GridView {
  let view = views.get(grid);
  if (!view) views.set(grid, (view = reactive<GridView>({ search: '', filters: {}, sort: null, asText: false })));
  return view;
}
