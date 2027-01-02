/** @type {import('tailwindcss').Config} */
export default {
  darkMode: "class",
  content: ["./index.html", "./src/**/*.{js,ts,jsx,tsx}"],
  theme: {
    extend: {
      fontFamily: {
        sans: ['"IBM Plex Sans Arabic"', '"Cairo"', "system-ui", "sans-serif"],
        mono: ['"JetBrains Mono"', '"Cascadia Code"', "ui-monospace", "monospace"],
      },
      colors: {
        canvas: "rgb(var(--canvas) / <alpha-value>)",
        card: "rgb(var(--card) / <alpha-value>)",
        borderSubtle: "rgb(var(--border) / <alpha-value>)",
        accent: "rgb(var(--accent) / <alpha-value>)",
        slate: {
          100: "rgb(var(--text) / <alpha-value>)",
          200: "rgb(var(--text-secondary) / <alpha-value>)",
          300: "rgb(var(--text-secondary) / <alpha-value>)",
          400: "rgb(var(--muted) / <alpha-value>)",
          500: "rgb(var(--muted) / <alpha-value>)",
          800: "rgb(var(--surface-hover) / <alpha-value>)",
          950: "#071624",
        },
        sky: {
          300: "rgb(var(--accent-text) / <alpha-value>)",
          400: "rgb(var(--accent-text) / <alpha-value>)",
          500: "#3cc4ef",
          600: "#126e9c",
        },
        emerald: { 400: "rgb(var(--positive) / <alpha-value>)" },
        amber: { 200: "rgb(var(--warning) / <alpha-value>)", 300: "rgb(var(--warning) / <alpha-value>)", 400: "rgb(var(--warning) / <alpha-value>)" },
        rose: { 200: "rgb(var(--danger) / <alpha-value>)", 300: "rgb(var(--danger) / <alpha-value>)", 400: "rgb(var(--danger) / <alpha-value>)" },
        purple: { 300: "rgb(var(--accent-text) / <alpha-value>)" },
      },
    },
  },
  plugins: [],
};
