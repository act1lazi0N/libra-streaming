import { progressFraction } from "@/lib/playback/history";

/** How much of a title was watched. */
export function ProgressBar({ item, testId }: { item: { positionMs: number; durationMs: number }; testId: string }) {
  const percent = Math.round(progressFraction(item) * 100);
  return (
    <span
      role="progressbar"
      aria-label="Tiến độ xem"
      aria-valuemin={0}
      aria-valuemax={100}
      aria-valuenow={percent}
      data-testid={testId}
      className="mt-3 block h-1.5 overflow-hidden rounded-full bg-zinc-800"
    >
      <span className="block h-full bg-amber-400" style={{ width: `${percent}%` }} />
    </span>
  );
}
