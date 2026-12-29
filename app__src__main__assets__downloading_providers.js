/* ============================================================================
   DOWNLOADING PROVIDERS  —  add your provider links in this file
   ============================================================================

   HOW TO ADD A PROVIDER
     1. Find the line  {name:"Provider 1", url:""},  below.
     2. Paste the provider link between the two quotes after  url:
        Example:  {name:"Provider 1", url:"https://my-provider.example.com/files"},
     3. (Optional) change the name that is shown in the app.
     4. Save / commit this file on GitHub and build the app again.

   Need a third provider? Copy a whole line and paste it under the last one.
   A line with an empty url:"" is ignored, so you can leave the empty slots as they are.

   Once a link is added, it appears in Settings > Downloading providers (with its own on/off switch).
   When you open any title and tap Download, website providers appear as search shortcuts.
   Selecting one opens that provider's website with the title pre-filled in its search URL.
   Streaming providers are never used for downloads.

   WHAT A PROVIDER LINK MUST DO
   For website providers (such as Ola Movies and Vega Movies), a normal website URL is enough.
   The app opens the website's search page using the selected title.

   JSON API providers are also supported. For those, the link must answer:

     GET <your link>?title=Dune&year=2021&type=movie
         (for series it also sends  type=series&season=1&episode=2)

   with JSON in this shape:

     {"files":[
        {"url":"https://.../Dune.2021.1080p.mkv",   <- required: direct link to the file (http or https)
         "name":"Dune.2021.1080p.mkv",              <- optional: file name
         "quality":"1080",                          <- optional: 2160, 1080, 720, 480 ...
         "size":"2.1 GB",                           <- optional: text or a number of bytes
         "lang":"Hindi",                            <- optional: language / dub name
         "ext":"mkv",                               <- optional
         "headers":{"Referer":"https://..."},       <- optional: headers needed to download the file
         "subtitles":[{"url":"https://.../en.srt","lang":"en","label":"English"}]   <- optional
        }
     ]}

   If the provider does not have the title it answers {"files":[]} and is simply not shown for that title.
   ============================================================================ */
window.DL_PROVIDER_SLOTS = [
  { name: "Ola Movies", url: "https://v7.olamovies.mov/" },
  { name: "Vega Movies", url: "https://vegamovies31.co.in/" },
];
