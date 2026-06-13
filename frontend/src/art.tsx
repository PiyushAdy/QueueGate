import { useId, type ReactNode } from "react";

type Cover = "afterhours" | "spectrum" | "sunset" | "future";

const skies: Record<Cover, readonly [string, string, string]> = {
  afterhours: ["#100b12", "#512019", "#f1a053"],
  spectrum: ["#0a1424", "#174864", "#adf5e9"],
  sunset: ["#211527", "#a84b3c", "#ffb965"],
  future: ["#071921", "#103d3b", "#b1f0ba"],
};

const beams = [
  "0,80 526,490 606,494 138,0",
  "200,0 596,499 626,501 316,0",
  "912,0 711,499 734,498 1031,0",
  "1160,0 735,507 770,513 1200,60",
];

const lasers = [
  "0,135 645,518 1200,72",
  "0,360 645,518 1200,236",
  "155,0 645,518 1075,0",
  "470,0 645,518 848,0",
];

const crowd = Array.from({ length: 34 }, (_, index) => {
  const x = index * 37 - 13;
  const y = 594 + ((index * 37) % 74);
  const radius = 9 + ((index * 13) % 12);
  return { x, y, radius };
});

function Afterhours({ light }: { light: string }) {
  return (
    <>
      <circle cx="690" cy="420" r="318" fill={light} />
      {beams.map((points, index) => (
        <polygon
          key={points}
          points={points}
          fill={index === 1 ? "#ff9d61" : "#f2673b"}
          opacity={0.14 + index * 0.028}
        />
      ))}
      <g fill="none" stroke="#f79861" opacity=".47">
        {lasers.map((points, index) => (
          <polyline
            key={points}
            points={points}
            strokeWidth={index === 0 ? 3 : 1.5}
          />
        ))}
      </g>
      <g fill="none" stroke="#d56846">
        {[0, 1, 2, 3, 4, 5].map((index) => (
          <path
            key={index}
            d={`M${348 + index * 36} 570 V${385 + index * 14} Q${348 + index * 36} ${265 + index * 28} 666 ${245 + index * 35} Q${984 - index * 36} ${265 + index * 28} ${984 - index * 36} ${385 + index * 14} V570`}
            strokeWidth={index === 1 ? 3 : 1.5}
            opacity={0.25 + index * 0.085}
          />
        ))}
      </g>
      <path d="M389 548H948V590H389Z" fill="#150c12" />
      <path d="M566 510H759V552H566Z" fill="#0d0a0e" />
      <path
        d="M576 510H748M405 555H930"
        stroke="#f08d55"
        strokeWidth="2"
        opacity=".7"
      />
      <g fill="#100a10">
        {crowd.map(({ x, y, radius }) => (
          <g key={x}>
            <circle cx={x} cy={y} r={radius} />
            <path
              d={`M${x - radius * 1.6} 720 V${y + 34} Q${x - radius * 1.5} ${y + 12} ${x} ${y + 12} Q${x + radius * 1.5} ${y + 12} ${x + radius * 1.6} ${y + 34} V720Z`}
            />
          </g>
        ))}
        <path d="M961 660l-19-91 11-9 25 71 17-16 18 10-33 50zM448 665l11-101 12-8 8 97z" />
      </g>
    </>
  );
}

function Spectrum({ light }: { light: string }) {
  return (
    <>
      <circle cx="760" cy="317" r="357" fill={light} />
      <g stroke="#8fe2dc" strokeWidth="2" opacity=".52">
        <path d="M0 524 576 356M0 579l576-198M1200 162 842 347M1200 238 839 356" />
        <path
          d="M0 575 576 367M873 371l327-87M834 388l366 36"
          stroke="#f1b76a"
        />
      </g>
      <g transform="translate(725 359) rotate(-13)">
        <path
          d="M0-233 239 158H-239Z"
          fill="#122e47"
          stroke="#a3e6df"
          strokeWidth="3"
        />
        <path d="M0-233 108 149H-239Z" fill="#25607a" />
        <path d="M0-233 239 158 108 149Z" fill="#22345a" />
        <path
          d="M0-233 108 149M-239 158l347-9 131 9"
          fill="none"
          stroke="#def3de"
          strokeWidth="3"
          opacity=".72"
        />
        <path d="M-145 94 68 8l102 109-76-29z" fill="#b0e0c9" opacity=".39" />
      </g>
      <path d="M0 604H1200V720H0Z" fill="#091625" opacity=".52" />
      <ellipse
        cx="780"
        cy="606"
        rx="329"
        ry="24"
        fill="#4ea2a8"
        opacity=".18"
      />
    </>
  );
}

function Sunset({ light }: { light: string }) {
  return (
    <>
      <circle cx="800" cy="375" r="348" fill={light} />
      <circle cx="803" cy="348" r="140" fill="#ffc67e" opacity=".85" />
      <path
        d="M0 476Q240 468 417 406T690 456Q875 532 1200 435V720H0Z"
        fill="#573044"
      />
      <path
        d="M0 565Q230 462 402 540T797 538Q1041 434 1200 550V720H0Z"
        fill="#3b2740"
      />
      <path d="M0 610Q375 542 560 627T1200 606V720H0Z" fill="#211a31" />
      <g stroke="#ffd097" fill="none" opacity=".31">
        {[0, 1, 2, 3, 4, 5, 6].map((offset) => (
          <path
            key={offset}
            d={`M${590 + offset * 19} ${621 + offset * 12} Q780 ${607 + offset * 12} ${980 - offset * 11} ${632 + offset * 11}`}
          />
        ))}
      </g>
      <g fill="#f8d9a5" opacity=".75">
        <circle cx="247" cy="223" r="2" />
        <circle cx="306" cy="178" r="3" />
        <circle cx="640" cy="139" r="2" />
        <circle cx="1030" cy="112" r="3" />
      </g>
    </>
  );
}

function Future({ light }: { light: string }) {
  return (
    <>
      <circle cx="785" cy="337" r="390" fill={light} />
      <g fill="none" stroke="#9de5bc">
        {[0, 1, 2, 3, 4, 5, 6, 7].map((index) => (
          <ellipse
            key={index}
            cx={760 + index * 12}
            cy={353 - index * 6}
            rx={305 - index * 24}
            ry={200 - index * 17}
            transform={`rotate(${-35 + index * 9} 780 350)`}
            opacity={0.19 + index * 0.065}
            strokeWidth={index === 7 ? 3 : 1.5}
          />
        ))}
        <path
          d="M0 471h160l36-34 34 55 45-130 48 125 45-51 33 33h114l19-24 41 58 18-34h607"
          opacity=".65"
          strokeWidth="2"
        />
        <path d="M0 492H1200M0 525H1200" opacity=".13" />
      </g>
      <circle cx="814" cy="332" r="36" fill="#c7f7ca" opacity=".62" />
      <circle cx="814" cy="332" r="71" fill={light} />
    </>
  );
}

const scenes: Record<Cover, (props: { light: string }) => ReactNode> = {
  afterhours: Afterhours,
  spectrum: Spectrum,
  sunset: Sunset,
  future: Future,
};

export function Artwork({
  name = "afterhours",
  className = "",
  label = "",
}: {
  name?: string | null;
  className?: string;
  label?: string;
}) {
  const id = useId().replace(/[^\w-]/g, "");
  const cover =
    name && Object.hasOwn(skies, name) ? (name as Cover) : "afterhours";
  const [dark, ground, highlight] = skies[cover];
  const Scene = scenes[cover];

  return (
    <div
      className={`artwork art-${cover} ${className}`}
      role={label ? "img" : undefined}
      aria-label={label || undefined}
      aria-hidden={label ? undefined : true}
    >
      <svg
        viewBox="0 0 1200 720"
        preserveAspectRatio="xMidYMid slice"
        focusable="false"
      >
        <defs>
          <linearGradient id={`${id}-sky`} x2=".9" y2="1">
            <stop stopColor={dark} />
            <stop offset="1" stopColor={ground} />
          </linearGradient>
          <radialGradient id={`${id}-light`}>
            <stop stopColor={highlight} stopOpacity=".67" />
            <stop offset="1" stopColor={highlight} stopOpacity="0" />
          </radialGradient>
        </defs>
        <rect width="1200" height="720" fill={`url(#${id}-sky)`} />
        <Scene light={`url(#${id}-light)`} />
      </svg>
    </div>
  );
}
