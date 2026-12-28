// Collapsed technical details of a failure under the catalog's label, bounded and styled through public tokens.

import { Show } from "solid-js";
import type { ErrorMessages } from "./ErrorMessages";
import styles from "./ErrorDetails.module.css";

/** Longer details are cut with "…"; the start of a remote's message carries its cause. */
const MAX_DETAILS_CHARS = 2000;

/**
 * Shows details, such as an ErrorMessage's, collapsed under messages.errorDetails across the full width of its
 * host's wrapping flex row. Renders nothing without details.
 *
 * A host restyles it through these CSS custom properties, which default to Go Mode's --color-* tokens:
 * --error-details-color and --error-details-font-size for the label, --error-details-focus for its focus ring,
 * and --error-details-text-color, --error-details-text-font-size, --error-details-text-background,
 * --error-details-text-border, --error-details-text-radius, --error-details-text-padding, and --error-details-text-max-height for the text.
 */
export function ErrorDetails(props: { details: string | null | undefined; messages: ErrorMessages }) {
  const text = () => {
    const details = props.details?.trim() ?? "";
    return details.length <= MAX_DETAILS_CHARS ? details : `${details.slice(0, MAX_DETAILS_CHARS - 1).trimEnd()}…`;
  };
  return (
    <Show when={text()}>
      {(details) => (
        <details class={styles.details}>
          <summary>{props.messages.errorDetails}</summary>
          <pre>{details()}</pre>
        </details>
      )}
    </Show>
  );
}
