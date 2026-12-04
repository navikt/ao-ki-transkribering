import { diffWordsWithSpace } from "diff";

export interface DiffPart {
  value: string;
  added?: boolean;
  removed?: boolean;
}

type DiffFn = (a: string, b: string, options: { timeout: number; maxEditLength: number }) => DiffPart[] | undefined;

/** Returns null when the texts are identical. */
export function summaryDiff(previous: string, current: string, diff: DiffFn = diffWordsWithSpace as DiffFn): DiffPart[] | null {
  if (previous === current) return null;
  let changes: DiffPart[] | undefined;
  // Bound synchronous diff work so a large rewrite cannot freeze recording controls.
  if (previous.length + current.length <= 100000) {
    try {
      changes = diff(previous, current, { timeout: 40, maxEditLength: 2000 });
    } catch {
      /* A whole-text replacement remains a valid comparison. */
    }
  }
  return changes ?? [{ value: previous, removed: true }, { value: current, added: true }];
}
