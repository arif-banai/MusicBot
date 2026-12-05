// Derived from webplayer-bundle-sample.js for tests: the TOTP array gained a
// fourth entry whose secret is not a quoted string (the bundle's own mapper
// tolerates this: `"string"==typeof t?...:t.map(...)`), so the checker must
// not silently drop it and report the list as complete.
let a=new i.l("getTrack","query","e7b1bf4e95cb3d733d48b442f93006e9712fd504e8b88d7a82e6e3bac9306a6b",null);
let n=new i.l("getAlbum","query","0b6ce3511e1b02e4a40fa95440f992acbe85080eb308af9194322d708fc1914f",null),a=new i.l("queryAlbumTracks","query","0b6ce3511e1b02e4a40fa95440f992acbe85080eb308af9194322d708fc1914f",null);
let mg=new aX.l("fetchPlaylist","query","9d10e82a075b6d371a5a8161fc8b1b802ca55971d52bb79d127a0251a432c57e",null),mE=new aX.l("fetchPlaylistMetadata","query","9d10e82a075b6d371a5a8161fc8b1b802ca55971d52bb79d127a0251a432c57e",null),mT=new aX.l("fetchPlaylistContents","query","9d10e82a075b6d371a5a8161fc8b1b802ca55971d52bb79d127a0251a432c57e",null),mv=new aX.l("getLists","query","130589ef0ac5ffc096b08ab11c031292812f91620665af1a339112ca3016c5c1",null);
let pN=new aX.l("fetchLibraryTracks","query","087278b20b743578a6262c2b0b4bcd20d879c503cc359a2285baf083ef944240",null),
let eB=[{secret:',7/*F("rLJ2oxaKL^f+E1xvP@N',version:61},{secret:'OmE{ZA.J^":0FG\\Uz?[@WW',version:60},{secret:"{iOFn;4}<1PFYKPV?5{%u14]M>/V0hDH",version:59},{secret:[1,2,3],version:58}].map(e=>{var t;let r,i;return{secret:(t=e.secret,r=[],r="string"==typeof t?t.split("").map((e,t)=>e.charCodeAt(0)^t%33+9):t.map((e,t)=>e^t%33+9),i=eM.from(r.join(""),"utf8").toString("hex"),ew.fromHex(i)),version:e.version}})[0],
({period:30,algorithm:"SHA1",digits:6,secret:eB.secret});
