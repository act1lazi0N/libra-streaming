// Shared Tailwind class strings (zinc/amber palette).
export const inputClass =
  "w-full rounded-lg border border-zinc-700 bg-zinc-900 px-3 py-2 text-zinc-100 placeholder:text-zinc-500 focus:border-amber-400 focus:outline-none focus:ring-1 focus:ring-amber-400";
export const primaryButtonClass =
  "inline-flex items-center justify-center rounded-lg bg-amber-400 px-4 py-2 font-medium text-zinc-950 hover:bg-amber-300 focus:outline-none focus:ring-2 focus:ring-amber-300 disabled:cursor-not-allowed disabled:opacity-50";
export const secondaryButtonClass =
  "inline-flex items-center justify-center rounded-lg border border-zinc-700 px-4 py-2 text-zinc-200 hover:border-zinc-500 hover:bg-zinc-900 focus:outline-none focus:ring-2 focus:ring-amber-300";
/** For cards and list rows. A busy button stays focusable: it is `aria-disabled`, not `disabled`. */
export const smallButtonClass =
  "inline-flex items-center justify-center rounded-md border border-zinc-700 px-2.5 py-1 text-xs text-zinc-200 hover:border-zinc-500 hover:bg-zinc-900 focus:outline-none focus:ring-2 focus:ring-amber-300 aria-disabled:cursor-not-allowed aria-disabled:opacity-50 aria-pressed:border-amber-400 aria-pressed:text-amber-300";
export const cardClass = "rounded-2xl border border-zinc-800 bg-zinc-900/60";
export const errorClass = "rounded-lg border border-red-900 bg-red-950/60 px-3 py-2 text-sm text-red-200";
