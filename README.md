# NovelSourcery Extensions

> **About this fork:** it adds two whole-book sources for [Tsundoku](https://github.com/tsundoku-otaku/tsundoku).
> Both download a book's EPUB and split it into chapters on the phone.
>
> - [`src/all/libgen`](src/all/libgen): Library Genesis. No account. The chapter list shows up while the
>   book is still downloading, and Popular suggests books similar to what you opened, using Z-Library's lists.
> - [`src/all/zlibrary`](src/all/zlibrary): Z-Library, through its app API. Browsing needs no account;
>   downloading needs one and counts against its daily limit.
> - [`lib/epub`](lib/epub): the EPUB reader both of them use.
>
> Build one with `./gradlew :src:all:libgen:assembleDebug` (JDK 17+ and the Android SDK). The APK ends
> up in `src/all/libgen/build/outputs/apk/debug/`. Tsundoku asks you to trust it after every update.
>
> These are not NovelSourcery's extensions, so please don't report problems with them upstream.

### Please give the repo a :star:

| Build                                                                                                                                                                               | Need Help?                                                                                                                                              |
|-------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|-------------------------------------------------------------------------------------------------------------------------------------------------------------|
| [![CI](https://github.com/novelsourcery/extensions-source/actions/workflows/build_push.yml/badge.svg)](https://github.com/novelsourcery/extensions-source/actions/workflows/build_push.yml) | [![Discord](https://img.shields.io/discord/1475252922190135479.svg?label=discord&labelColor=7289da&color=2c2f33&style=flat)](https://discord.gg/JG2K2jTjd6) |

## Usage
**If you are new to repository/extensions, please read the [NovelSourcery Getting Started guide](https://novelsourcery.github.io/docs/guides/getting-started#adding-the-extension-repo) first.**

* You can add our repo by visiting the [NovelSourcery Website](https://novelsourcery.github.io/add-repo)
* Otherwise, copy & paste the following URL: https://github.com/NovelSourcery/extensions/raw/repo/index.pb

## Requests

To request a new source or bug fix, [create an issue](https://github.com/novelsourcery/extensions-source/issues/new/choose).

Please note that creating an issue does not mean that the source will be added or fixed in a timely
fashion, because the work is volunteer-based. Some sources may also be impossible to do or prohibitively
difficult to maintain.

If you would like to see a request fulfilled and have the necessary skills to do so, consider contributing!
Issues are up-for-grabs for any developer if there is no assigned user already.

## Contributing

Contributions are welcome!

Check out the repo's [issue backlog](https://github.com/novelsourcery/extensions-source/issues) for source requests and bug reports.

## License

    Copyright 2015 Javier Tomás

    Licensed under the Apache License, Version 2.0 (the "License");
    you may not use this file except in compliance with the License.
    You may obtain a copy of the License at

    http://www.apache.org/licenses/LICENSE-2.0

    Unless required by applicable law or agreed to in writing, software
    distributed under the License is distributed on an "AS IS" BASIS,
    WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
    See the License for the specific language governing permissions and
    limitations under the License.

## Disclaimer

This project does not have any affiliation with the content providers available.

This project is not affiliated with Tsundoku/Tachiyomi. Don't ask for help about these extensions at the
official support means of Tsundoku/Tachiyomi. All credits to the codebase goes to the original contributors.
