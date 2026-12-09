import { hostName } from '@lynativekit/core';

/**
 * Helpers for the `<input>` / `<textarea>` elements of this package. The element itself is native; these call
 * its UI methods through `lynx.createSelectorQuery()`. Each resolves true when the element answered success.
 */

/** Element names the host registers by default. */
export const INPUT_ELEMENT = 'input';
export const TEXTAREA_ELEMENT = 'textarea';

/** Id for a hidden, always-mounted input used to close the keyboard window-wide (`node.imeCloser`, configurable). */
export const imeCloserId = (): string => hostName('node.imeCloser');

function invoke(selector: string, method: string, params: Record<string, unknown>): Promise<boolean> {
  return new Promise((resolve) => {
    try {
      lynx
        .createSelectorQuery()
        .select(selector)
        .invoke({
          method,
          params,
          success: () => resolve(true),
          fail: () => resolve(false),
        })
        .exec();
    } catch {
      resolve(false);
    }
  });
}

export const Input = {
  /** Hides the keyboard and drops focus. */
  blur: (selector: string): Promise<boolean> => invoke(selector, 'blur', {}),

  /** Focuses the element and shows the keyboard. */
  focus: (selector: string): Promise<boolean> => invoke(selector, 'focus', {}),

  /** Replaces the text; `cursor` places the caret (default: end). */
  setValue: (selector: string, value: string, cursor?: number): Promise<boolean> =>
    invoke(selector, 'setValue', cursor === undefined ? { value } : { value, cursor }),

  /** Selects `[selectionStart, selectionEnd)`. */
  setSelectionRange: (selector: string, selectionStart: number, selectionEnd: number = selectionStart): Promise<boolean> =>
    invoke(selector, 'setSelectionRange', { selectionStart, selectionEnd }),

  /** Blurs the hidden keyboard closer (render `<input id={imeCloserId()} />` once, off screen). */
  closeKeyboard: (): Promise<boolean> => invoke(`#${imeCloserId()}`, 'blur', {}),
} as const;
