import { createTheme, type Theme } from '@mui/material/styles';

// Material 3 tokens, one restrained colour (Kotatsu-like: rows are rows,
// hierarchy by size/spacing, no seed-colour wash, NO divider lines anywhere).
// Bold shapes: large superellipse-ish radii, pill controls; data never deforms.
const FONT = '"Roboto Flex","Roboto","Noto Sans SC",system-ui,sans-serif';

export function makeTheme(mode: 'light' | 'dark'): Theme {
  const dark = mode === 'dark';
  return createTheme({
    palette: {
      mode,
      primary: dark
        ? { main: '#7fd4d9', onPrimary: '#00373a', container: '#004f53', onContainer: '#a0f0f4' } as never
        : { main: '#00696d', onPrimary: '#ffffff', container: '#a0f0f4', onContainer: '#002022' } as never,
      secondary: dark ? { main: '#b1cbd0' } : { main: '#4a6367' },
      error: dark ? { main: '#ffb4ab' } : { main: '#ba1a1a' },
      background: dark
        ? { default: '#0e1415', paper: '#161d1e' }
        : { default: '#f4fafa', paper: '#ffffff' },
      surface: dark ? '#0e1415' : '#f4fafa',
      text: dark
        ? { primary: '#dde4e5', secondary: '#bec8ca' }
        : { primary: '#161d1e', secondary: '#3f484a' },
    } as never,
    shape: { borderRadius: 20 },
    typography: {
      fontFamily: FONT,
      h4: { fontWeight: 650, letterSpacing: '-0.02em' },
      h6: { fontWeight: 600 },
      button: { textTransform: 'none', fontWeight: 600 },
    },
    components: {
      MuiCssBaseline: {
        styleOverrides: {
          body: { margin: 0 },
          video: { backgroundColor: '#000' },
          // No divider lines: kill every hr / list divider rendering.
          hr: { display: 'none' },
        },
      },
      MuiButton: {
        styleOverrides: {
          root: { borderRadius: 999, paddingInline: 22, minHeight: 48, boxShadow: 'none' },
          contained: { boxShadow: 'none', '&:hover': { boxShadow: 'none' } },
        },
      },
      MuiIconButton: {
        styleOverrides: { root: { borderRadius: '38% 62% 55% 45% / 45% 40% 60% 55%' } },
      },
      MuiPaper: { styleOverrides: { root: { backgroundImage: 'none' } } },
      MuiCard: {
        styleOverrides: {
          root: {
            borderRadius: 32,
            border: 'none',
            boxShadow: 'none',
            backgroundColor: dark ? '#1b2324' : '#e9f2f2',
          },
        },
      },
      MuiTextField: { defaultProps: { variant: 'filled' } },
      MuiFilledInput: {
        styleOverrides: {
          root: {
            borderRadius: 18,
            backgroundColor: dark ? '#242e2f' : '#e2ecec',
            '&:before, &:after': { display: 'none' }, // underline = divider line; gone
            '&:hover': { backgroundColor: dark ? '#2a3536' : '#d9e6e6' },
            '&.Mui-focused': { backgroundColor: dark ? '#2a3536' : '#d9e6e6' },
          },
        },
      },
      MuiChip: { styleOverrides: { root: { borderRadius: 999, border: 'none' } } },
      MuiSnackbarContent: { styleOverrides: { root: { borderRadius: 18 } } },
      MuiDialog: { styleOverrides: { paper: { borderRadius: 32 } } },
      MuiListItemButton: { styleOverrides: { root: { borderRadius: 18 } } },
    },
  });
}
