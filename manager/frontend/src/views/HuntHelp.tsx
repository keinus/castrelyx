import { CircleHelp } from "lucide-react";
import { Popover } from "radix-ui";
import { cloneElement, memo, useEffect, useId, useRef, useState, type ReactElement } from "react";

export const HuntHelp = memo(function HuntHelp({ label, children }: { label: string; children: string }) {
  const [open, setOpen] = useState(false);
  const id = useId();
  const trigger = useRef<HTMLButtonElement>(null);
  const closeTimer = useRef<number | undefined>(undefined);
  useEffect(() => () => window.clearTimeout(closeTimer.current), []);

  function show() {
    window.clearTimeout(closeTimer.current);
    setOpen(true);
  }

  function leave() {
    window.clearTimeout(closeTimer.current);
    closeTimer.current = window.setTimeout(() => setOpen(false), 160);
  }

  return (
    <>
      <button
        ref={trigger}
        type="button"
        className="hw-help-trigger"
        aria-label={`${label} 설명`}
        aria-describedby={open ? id : undefined}
        onFocus={show}
        onBlur={() => setOpen(false)}
        onPointerEnter={(event) => {
          if (event.pointerType !== "touch") show();
        }}
        onPointerLeave={(event) => {
          if (event.pointerType !== "touch") leave();
        }}
        onClick={show}
      >
        <CircleHelp size={14} aria-hidden="true" />
      </button>
      {open && (
        <Popover.Root open onOpenChange={setOpen}>
          <Popover.Anchor virtualRef={trigger} />
          <Popover.Portal>
            <Popover.Content
              id={id}
              role="tooltip"
              className="hw-help-tooltip"
              side="top"
              sideOffset={5}
              collisionPadding={12}
              hideWhenDetached
              onOpenAutoFocus={(event) => event.preventDefault()}
              onCloseAutoFocus={(event) => event.preventDefault()}
              onPointerEnter={show}
              onPointerLeave={leave}
            >
              {children}
            </Popover.Content>
          </Popover.Portal>
        </Popover.Root>
      )}
    </>
  );
});

type ControlProps = { id?: string; "aria-describedby"?: string };

export function HuntField({
  label,
  help,
  className = "",
  checkbox = false,
  children,
}: {
  label: string;
  help: string;
  className?: string;
  checkbox?: boolean;
  children: ReactElement<ControlProps>;
}) {
  const generatedId = useId();
  const id = children.props.id ?? generatedId;
  const descriptionId = `${id}-help`;
  const control = cloneElement(children, {
    id,
    "aria-describedby": [children.props["aria-describedby"], descriptionId]
      .filter(Boolean)
      .join(" "),
  });

  return (
    <div className={`hw-field ${checkbox ? "hw-field-check" : ""} ${className}`}>
      {checkbox && control}
      <div className="hw-field-caption">
        <label htmlFor={id}>{label}</label>
        <HuntHelp label={label}>{help}</HuntHelp>
      </div>
      {!checkbox && control}
      <span id={descriptionId} hidden>{help}</span>
    </div>
  );
}
