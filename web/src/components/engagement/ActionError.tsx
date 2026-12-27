/** Why the last change was not made; pressing the same button tries again. */
export function ActionError({ message }: { message: string | null }) {
  return message ? (
    <p role="alert" data-testid="engagement-error" className="w-full text-xs text-red-300">
      {message}
    </p>
  ) : null;
}
