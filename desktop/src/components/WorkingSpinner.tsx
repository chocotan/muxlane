import React from "react";

const LEFT_COL_INDICES = [0, 7, 6, 5] as const;
const RIGHT_COL_INDICES = [1, 2, 3, 4] as const;

interface WorkingSpinnerProps {
  /** Tailwind background color class for the 8 square dots (defaults to `bg-working`). */
  colorClassName?: string;
  className?: string;
}

/**
 * 2x4 clockwise rotating square-dot spinner matching the Rust GPUI `render_pi_loading_spinner`.
 */
export const WorkingSpinner: React.FC<WorkingSpinnerProps> = ({
  colorClassName = "bg-working",
  className = "",
}) => {
  const renderColumn = (indices: readonly number[]) => (
    <span className="flex flex-col gap-[1.5px]">
      {indices.map((index) => (
        <span
          key={index}
          className={`block h-[2.5px] w-[2.5px] ${colorClassName}`}
          style={{
            animation: "mux-dot-spin 1s steps(1, end) infinite",
            animationDelay: `-${((8 - index) % 8) * 0.125}s`,
          }}
        />
      ))}
    </span>
  );

  return (
    <span
      aria-hidden="true"
      className={`inline-flex h-3.5 w-3.5 shrink-0 items-center justify-center gap-[2.5px] ${className}`}
    >
      {renderColumn(LEFT_COL_INDICES)}
      {renderColumn(RIGHT_COL_INDICES)}
    </span>
  );
};
